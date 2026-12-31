package top.mythcraft.flux.scene

import com.mojang.logging.LogUtils
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.phys.Vec3
import top.mythcraft.flux.Flux
import top.mythcraft.flux.drawing.FluxCanvas
import top.mythcraft.flux.drawing.FluxPicture
import top.mythcraft.flux.scene.backend.Audience
import top.mythcraft.flux.scene.backend.FluxSceneRegistry
import top.mythcraft.flux.scene.backend.Placement
import top.mythcraft.flux.scene.backend.Viewer
import java.util.UUID

/**
 * 可提前构造，首次有效放置在服务器线程注册。每 Tick 续报，按放置键取最后一次有效声明。
 * 共享放置传空集合会撤销本轮同键声明。非空集合中失效的会话被忽略，
 * 全部失效时保留本轮已有声明，避免迟到的旧会话撤销新会话的放置。
 */
class FluxScene(val sceneId: String) : AutoCloseable {
    private data class Key(val id: String, val owner: UUID? = null)
    private class Request(
        val level: ServerLevel,
        val viewers: Audience,
        val position: Vec3,
        val orientation: FluxOrientation,
        val content: (ServerLevel) -> FluxPicture,
    )

    private var registered = false
    private var pending = linkedMapOf<Key, Request>()
    private var batch = linkedMapOf<Key, Request>()
    private val placements = mutableMapOf<Key, Placement>()
    private val failures = mutableMapOf<Key, Long>()
    var isClosed = false
        private set

    fun place(
        id: String,
        viewers: Collection<ServerPlayer>,
        position: Vec3,
        orientation: FluxOrientation = FluxOrientation.WORLD,
        content: FluxCanvas.() -> Unit
    ) =
        declare(Key(id), viewers, position, orientation) { Flux.picture(it.registryAccess(), content) }

    fun place(
        id: String,
        viewers: Collection<ServerPlayer>,
        position: Vec3,
        picture: FluxPicture,
        orientation: FluxOrientation = FluxOrientation.WORLD
    ) =
        declare(Key(id), viewers, position, orientation) { picture }

    fun place(
        id: String,
        viewer: ServerPlayer,
        position: Vec3,
        orientation: FluxOrientation = FluxOrientation.WORLD,
        content: FluxCanvas.() -> Unit
    ) =
        declare(Key(id, viewer.uuid), listOf(viewer), position, orientation) {
            Flux.picture(
                it.registryAccess(),
                content
            )
        }

    fun place(
        id: String,
        viewer: ServerPlayer,
        position: Vec3,
        picture: FluxPicture,
        orientation: FluxOrientation = FluxOrientation.WORLD
    ) =
        declare(Key(id, viewer.uuid), listOf(viewer), position, orientation) { picture }

    private fun checkOpen() {
        check(!isClosed && (!registered || FluxSceneRegistry.onThread())) { "Scene unavailable: $sceneId" }
    }

    private fun declare(
        key: Key,
        players: Collection<ServerPlayer>,
        position: Vec3,
        orientation: FluxOrientation,
        content: (ServerLevel) -> FluxPicture,
    ) {
        checkOpen()
        require(key.id.isNotBlank() && position.x.isFinite() && position.y.isFinite() && position.z.isFinite()) {
            "Invalid placement $sceneId/$key"
        }
        check(FluxSceneRegistry.onThread()) { "Place on the running server thread: $sceneId" }
        val viewers: Audience = linkedMapOf()
        for (player in players) {
            if (player.isRemoved) continue
            val viewer = Viewer(player)
            if (!viewer.current()) continue
            viewers[viewer.id] = viewer
        }
        checkOpen()
        if (viewers.isEmpty()) {
            if (players.isEmpty()) pending.remove(key)
            return
        }
        val level = viewers.values.first().level
        require(viewers.values.all { it.level === level }) { "Mixed worlds: $sceneId/$key" }
        require(FluxSceneRegistry.owns(level)) { "Foreign server: $sceneId/$key" }
        if (!registered) {
            FluxSceneRegistry.register(this)
            registered = true
        }
        pending[key] = Request(level, viewers, position, orientation, content)
    }

    fun remove(id: String) {
        checkOpen()
        pending.remove(Key(id))
    }

    fun remove(id: String, viewer: ServerPlayer) {
        checkOpen()
        val key = Key(id, viewer.uuid)
        if (pending[key]?.viewers?.get(viewer.uuid)?.matches(viewer) == true) pending.remove(key)
    }

    fun removeViewer(viewer: ServerPlayer) {
        checkOpen()
        pending.values.forEach { it.viewers.revoke(viewer) }
    }

    private fun Audience.revoke(player: ServerPlayer) {
        if (get(player.uuid)?.matches(player) == true) remove(player.uuid)
    }

    fun clear() {
        checkOpen()
        pending.clear()
    }

    internal fun disconnect(player: ServerPlayer) {
        removeViewer(player)
        batch.values.forEach { it.viewers.revoke(player) }
        placements.values.forEach { it.allowed.revoke(player) }
    }

    internal fun unload(level: ServerLevel) {
        pending.values.removeIf { it.level === level }
        batch.values.filter { it.level === level }.forEach { it.viewers.clear() }
        placements.entries.removeIf { (_, placement) ->
            (placement.level === level).also { if (it) placement.close() }
        }
    }

    internal fun freeze() {
        val old = batch
        batch = pending
        pending = old
    }

    internal fun render() {
        placements.entries.removeIf { (key, placement) ->
            (batch[key]?.level !== placement.level).also { if (it) placement.close() }
        }
        failures.keys.retainAll(batch.keys)
        try {
            for ((key, request) in batch) {
                if (isClosed) break
                try {
                    submit(key, request)
                } catch (error: Exception) {
                    placements.remove(key)?.close()
                    val now = System.nanoTime()
                    val last = failures[key]
                    if (last == null || now - last > 5_000_000_000L) {
                        failures[key] = now
                        LOG.error("Flux scene $sceneId, placement $key", error)
                    }
                }
            }
        } finally {
            batch.clear()
        }
    }

    private fun submit(key: Key, request: Request) {
        val viewers = request.viewers
        viewers.values.removeIf { !it.current() }
        val picture = if (viewers.isEmpty()) null else request.content(request.level)
        if (isClosed) return
        viewers.values.removeIf { !it.current() }
        val level = request.level
        if (picture == null || viewers.isEmpty() || level.server.getLevel(level.dimension()) !== level) {
            placements.remove(key)?.close()
            return
        }
        val placement = placements.getOrPut(key) { Placement(level) }
        placement.show(viewers, request.position, request.orientation, picture)
    }

    override fun close() {
        if (isClosed) return
        checkOpen()
        isClosed = true
        if (registered) FluxSceneRegistry.unregister(this)
        pending.clear()
        batch.values.forEach { it.viewers.clear() }
        placements.values.forEach { it.close() }
        placements.clear()
        failures.clear()
    }

    private companion object {
        val LOG = LogUtils.getLogger()
    }
}
