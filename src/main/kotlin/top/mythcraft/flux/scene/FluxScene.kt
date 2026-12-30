package top.mythcraft.flux.scene

import com.mojang.logging.LogUtils
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.slf4j.Logger
import top.mythcraft.flux.scene.backend.FluxCommandBuffer
import top.mythcraft.flux.scene.backend.FluxDisplayPool
import top.mythcraft.flux.scene.backend.FluxSceneRegistry
import java.util.*

/**
 * 声明式显示场景：每 tick 调用 [view] 声明个人画面，或调用 [viewGroup] 声明共享画面，
 * 由 [FluxSceneRegistry] 在 `END_SERVER_TICK` 执行 diff 并应用到实体。
 *
 * 每个个人画面和每个分组各有一份独立画布。未声明或没有观众的画布自动销毁。
 * 构造即注册到 [FluxSceneRegistry]，用 [destroy] 显式注销并释放全部实体。
 *
 * @param sceneId 场景标识（仅用于日志与调试，不参与运行时隔离）
 */
class FluxScene(private val sceneId: String) {
    companion object {
        private const val REANCHOR_THRESHOLD_SQ = 104.0 * 104.0 // 画面原点约 120 格一跳。viewRange 2.5 ≈ 160
    }

    private val logger: Logger = LogUtils.getLogger()

    private class CanvasRuntime(
        var anchor: Vec3,
        val pool: FluxDisplayPool,
        val requested: MutableSet<UUID>? = null,
        var content: (FluxCanvas.() -> Unit)? = null,
        var screenCenter: Vec3 = Vec3.ZERO,
        var orientation: Matrix4d = Matrix4d(),
        var activeThisTick: Boolean = false,
    )

    private val canvases = HashMap<UUID, CanvasRuntime>()
    private val groups = HashMap<String, CanvasRuntime>()
    private val toDestroy: MutableList<FluxDisplayPool> = mutableListOf()
    private var consecutiveFailures = 0
    private var destroyed = false

    // 渲染期复用的画布与基础矩阵，避免每观众每 tick 分配 FluxCanvas/Matrix4d
    private val renderCanvas = FluxCanvas()
    private val renderBase = Matrix4d()

    init {
        FluxSceneRegistry.register(this)
    }

    /**
     * 声明（更新）某个观众本 tick 的画面。每 tick 需对每个仍在观看的观众调用一次，
     * 否则其画布会被当作「离开」而销毁。
     *
     * @param viewer 观众
     * @param screenCenter 屏幕锚点（画布实体放置的位置；漂移超过阈值时传送该实体）
     * @param orientation 屏幕朝向矩阵
     * @param content 声明式内容块，在 [FluxCanvas] 上绘制本观众的画面
     * @see FluxCanvas.screenOrientation
     */
    fun view(viewer: ServerPlayer, screenCenter: Vec3, orientation: Matrix4d, content: FluxCanvas.() -> Unit) {
        if (destroyed) return
        val runtime = canvases[viewer.uuid]
        if (runtime == null || !runtime.pool.isSameLevel(viewer.level())) {
            runtime?.let { toDestroy.add(it.pool) }
            val created = CanvasRuntime(
                screenCenter,
                FluxDisplayPool(viewer.level(), viewer.uuid, screenCenter)
            )
            canvases[viewer.uuid] = created
            fill(created, screenCenter, orientation, content)
        } else {
            fill(runtime, screenCenter, orientation, content)
        }
    }

    /**
     * 声明本 tick 共享同一世界坐标、朝向和内容的观众。每组仅绘制一次。
     * [groupId] 在当前场景内有效，同 tick 重复调用以最后一次为准。空组或未声明的组会被释放。
     * 可同时观看多个组和个人画面。观众必须位于同一个 ServerLevel。
     */
    fun viewGroup(
        groupId: String,
        viewers: Collection<ServerPlayer>,
        screenCenter: Vec3,
        orientation: Matrix4d,
        content: FluxCanvas.() -> Unit
    ) {
        if (destroyed) return
        val previous = groups[groupId]
        val level = viewers.firstOrNull()?.level()
        if (level == null) {
            previous?.activeThisTick = false
            return
        }
        require(viewers.all { it.level() === level }) { "Group '$groupId' spans multiple levels" }
        val runtime = if (previous == null || !previous.pool.isSameLevel(level)) {
            previous?.let { toDestroy.add(it.pool) }
            CanvasRuntime(
                screenCenter,
                FluxDisplayPool(level, null, screenCenter),
                ObjectOpenHashSet()
            ).also { groups[groupId] = it }
        } else {
            previous
        }
        val requested = checkNotNull(runtime.requested)
        requested.clear()
        for (player in viewers) requested.add(player.uuid)
        fill(runtime, screenCenter, orientation, content)
    }

    private fun fill(
        runtime: CanvasRuntime,
        screenCenter: Vec3,
        orientation: Matrix4d,
        content: FluxCanvas.() -> Unit
    ) {
        runtime.content = content
        runtime.screenCenter = screenCenter
        runtime.orientation = orientation
        runtime.activeThisTick = true
    }

    /** 移除个人画面及本帧各组中的该观众，实体变更在 tick 末生效。 */
    fun removeViewer(viewer: ServerPlayer) {
        if (destroyed) return
        canvases.remove(viewer.uuid)?.let { toDestroy.add(it.pool) }
        for (group in groups.values) group.requested?.remove(viewer.uuid)
    }

    /** 销毁：注销 registry 并释放全部画布实体，之后不可再使用。幂等。 */
    fun destroy() {
        if (destroyed) return
        destroyed = true
        FluxSceneRegistry.unregister(this)
        FluxSceneRegistry.queueDestroy(toDestroy)
        FluxSceneRegistry.queueDestroy(canvases.values.map(CanvasRuntime::pool))
        FluxSceneRegistry.queueDestroy(groups.values.map(CanvasRuntime::pool))
        toDestroy.clear()
        canvases.clear()
        groups.clear()
    }

    internal fun render(buffer: FluxCommandBuffer) {
        toDestroy.forEach { it.destroy(buffer) }
        toDestroy.clear()

        renderAll(canvases.values, buffer)
        renderAll(groups.values, buffer)
    }

    private fun renderAll(runtimes: MutableCollection<CanvasRuntime>, buffer: FluxCommandBuffer) {
        if (runtimes.isEmpty()) return
        val iterator = runtimes.iterator()
        while (iterator.hasNext()) {
            val runtime = iterator.next()
            val requested = runtime.requested
            if (!runtime.activeThisTick || requested?.isEmpty() == true) {
                iterator.remove()
                runtime.pool.destroy(buffer)
                continue
            }
            runtime.activeThisTick = false
            if (runtime.anchor.distanceToSqr(runtime.screenCenter) > REANCHOR_THRESHOLD_SQ) {
                runtime.pool.reanchor(runtime.screenCenter, buffer)
                runtime.anchor = runtime.screenCenter
            }
            renderBase.identity()
                .translate(
                    runtime.screenCenter.x - runtime.anchor.x,
                    runtime.screenCenter.y - runtime.anchor.y,
                    runtime.screenCenter.z - runtime.anchor.z
                )
                .mul(runtime.orientation)
            renderCanvas.begin(renderBase)
            runtime.content?.invoke(renderCanvas)
            if (requested == null) {
                runtime.pool.diff(renderCanvas.nodes, buffer)
            } else {
                runtime.pool.diffGroup(renderCanvas.nodes, requested, buffer)
            }
        }
    }

    internal fun noteFailure(e: Exception): Boolean {
        consecutiveFailures++
        if (consecutiveFailures == 1 || consecutiveFailures % 100 == 0) {
            logger.error("An error occurred while FluxScene '$sceneId' rendering", e)
        }
        return consecutiveFailures >= 3
    }

    internal fun noteSuccess() {
        consecutiveFailures = 0
    }
}
