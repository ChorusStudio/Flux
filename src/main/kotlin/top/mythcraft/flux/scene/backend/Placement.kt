package top.mythcraft.flux.scene.backend

import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Display
import net.minecraft.world.item.ItemStack
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import top.mythcraft.flux.drawing.DisplayKind
import top.mythcraft.flux.drawing.DrawingRuntime
import top.mythcraft.flux.drawing.FluxPicture
import top.mythcraft.flux.scene.FluxOrientation

/** 一个放置独占一组世界实体。即使写入中断，owned 也覆盖所有已申请的对象。 */
internal class Placement(val level: ServerLevel) {
    var allowed: Audience = linkedMapOf()
        private set
    private var drawing = DrawingRuntime()
    private val owned = linkedSetOf<Display>()
    private val fresh = mutableListOf<Display>()
    private val acquireDisplay = ::acquire
    private val retireDisplay = ::recycle
    private class Idle(val entity: Display, val since: Long)
    private val texts = ArrayDeque<Idle>()
    private val items = ArrayDeque<Idle>()
    private var anchor: Vec3? = null
    private var following = false
    private var closed = false
    private val trackers get() = level.chunkSource.chunkMap.entityMap

    fun show(viewers: Audience, position: Vec3, orientation: FluxOrientation, picture: FluxPicture) {
        prune(texts)
        prune(items)
        removeDeparted(viewers)
        val joining = viewers.values.filter { it.id !in allowed }
        val next = chooseAnchor(viewers, position, picture)
        if (!level.isLoaded(BlockPos.containing(next))) {
            reset()
            return
        }
        val moved = anchor != next
        val jump = moved && requiresSnap(next, picture)
        if (moved) moveAnchor(next)
        val root = orientation.compose(
            Matrix4d().translation(
                position.x - next.x,
                position.y - next.y,
                position.z - next.z,
            )
        )
        val changed = drawing.apply(picture, root, jump, retireDisplay, acquireDisplay)
        following = picture.followsPosition
        if (closed) return

        // 原版因距离或区块变化发起的重新配对也会读取同一份缓存。
        val checkPosition = moved || joining.isNotEmpty()
        if (changed || checkPosition) publishChanges(checkPosition)
        viewers.values.removeIf { !it.current() }
        if (closed || viewers.isEmpty()) {
            reset()
            return
        }
        allowed.keys.retainAll(viewers.keys)
        allowed.putAll(viewers)
        if (joining.isNotEmpty()) pairJoining(joining)
        spawnFresh()
    }

    private fun removeDeparted(viewers: Audience) {
        val leaving = allowed.values.filter { viewers[it.id]?.matches(it.player) != true }
        if (leaving.isEmpty()) return
        for (viewer in leaving) allowed.remove(viewer.id)
        for (entity in owned) {
            val tracker = trackers.get(entity.id) ?: continue
            for (viewer in leaving) tracker.updatePlayer(viewer.player)
        }
    }

    private fun requiresSnap(next: Vec3, picture: FluxPicture): Boolean {
        val previous = anchor ?: return true
        return !following || !picture.followsPosition || previous.distanceToSqr(next) > 1024.0
    }

    private fun moveAnchor(next: Vec3) {
        anchor = next
        for (entity in owned) if (!entity.isRemoved) entity.setPos(next)
    }

    private fun pairJoining(joining: List<Viewer>) {
        for (entity in owned) {
            val tracker = trackers.get(entity.id) ?: continue
            for (viewer in joining) if (allowed[viewer.id] === viewer) tracker.updatePlayer(viewer.player)
        }
    }

    private fun spawnFresh() {
        for (entity in fresh) {
            check(!closed && allowed.isNotEmpty() && level.addFreshEntity(entity)) { "Could not spawn ${entity.id}" }
        }
        fresh.clear()
    }

    private fun publishChanges(checkPosition: Boolean) {
        for (entity in owned) {
            if (entity.isRemoved || (!checkPosition && !entity.entityData.isDirty)) continue
            val sync = trackers.get(entity.id)?.serverEntity ?: continue // fresh 尚未入世
            // 只让原版推进相对移动基准。留组者先收到位移，新观众随后按同一基准配对。
            if (checkPosition && sync.positionBase != entity.trackingPosition()) {
                sync.sendChanges()
            }
            if (entity.entityData.isDirty) sync.sendDirtyEntityData()
        }
    }

    private fun chooseAnchor(viewers: Audience, pos: Vec3, picture: FluxPicture): Vec3 {
        val old = anchor ?: return pos
        if (picture.followsPosition || old.distanceToSqr(pos) > 104.0 * 104.0) return pos
        val block = BlockPos.containing(old)
        if (!level.isLoaded(block)) return pos
        if (old == pos) return old
        val target = BlockPos.containing(pos)
        val chunks = level.chunkSource.chunkMap
        // 低视距下不要让跟随玩家的画面滞留在已离开追踪范围的区块。
        for (viewer in viewers.values) {
            val player = viewer.player
            if (!chunks.isChunkTracked(player, block.x shr 4, block.z shr 4) &&
                chunks.isChunkTracked(player, target.x shr 4, target.z shr 4)
            ) {
                return pos
            }
        }
        return old
    }

    private fun acquire(kind: DisplayKind): Display {
        check(!closed)
        val pool = if (kind == DisplayKind.TEXT) texts else items
        while (pool.isNotEmpty()) {
            val entity = pool.removeLast().entity
            if (!entity.isRemoved) return entity
            owned.remove(entity)
        }
        val entity = when (kind) {
            DisplayKind.TEXT -> FluxTextDisplay(level, allowed)
            DisplayKind.ITEM -> FluxItemDisplay(level, allowed)
        }
        owned.add(entity)
        fresh.add(entity)
        entity.setPos(checkNotNull(anchor))
        entity.setViewRange(2.5f)
        entity.setPosRotInterpolationDuration(0)
        return entity
    }

    private fun recycle(entity: Display) {
        if (closed) return
        val pool = if (entity is Display.TextDisplay) texts else items
        if (entity.isRemoved || pool.size >= MAX_IDLE) {
            discard(entity)
            return
        }
        entity.setTransformationInterpolationDuration(0)
        entity.setTransformation(com.mojang.math.Transformation.identity())
        entity.setBillboardConstraints(Display.BillboardConstraints.FIXED)
        entity.setBrightnessOverride(null)
        when (entity) {
            is Display.TextDisplay -> {
                entity.setText(Component.empty())
                entity.setFlags(0)
                entity.setTextOpacity(0)
                entity.setBackgroundColor(0)
            }
            is Display.ItemDisplay -> entity.setItemStack(ItemStack.EMPTY)
        }
        pool.addLast(Idle(entity, level.gameTime))
    }

    private fun prune(pool: ArrayDeque<Idle>) {
        if (pool.isEmpty()) return
        val now = level.gameTime
        pool.removeAll { idle ->
            val expired = idle.entity.isRemoved || now - idle.since >= IDLE_TICKS
            if (expired) discard(idle.entity)
            expired
        }
    }

    private fun discard(entity: Display) {
        owned.remove(entity)
        FluxSceneRegistry.discardLater(entity)
    }

    private fun reset() {
        allowed.clear()
        allowed = linkedMapOf()
        owned.forEach(FluxSceneRegistry::discardLater)
        owned.clear()
        texts.clear()
        items.clear()
        fresh.clear()
        drawing = DrawingRuntime()
        anchor = null
        following = false
    }

    fun close() {
        closed = true
        reset()
    }

    private companion object {
        const val MAX_IDLE = 128
        const val IDLE_TICKS = 200L
    }
}
