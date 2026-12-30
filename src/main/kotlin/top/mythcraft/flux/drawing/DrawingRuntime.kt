package top.mythcraft.flux.drawing

import com.mojang.math.Transformation
import net.minecraft.util.Brightness
import net.minecraft.world.entity.Display
import net.minecraft.world.item.ItemStack
import org.joml.Matrix4d
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.Collections
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sign

internal enum class DisplayKind { TEXT, ITEM }

/** 独立模板与入世对象共享匹配和属性写入，创建和退出由各自的持有者处理。 */
internal class DrawingRuntime {
    private var slots = linkedMapOf<String, Slot>()
    private var published: Map<String, Display>? = null
    val displays: Map<String, Display>
        get() = published ?: Collections.unmodifiableMap(slots.mapValues { it.value.entity })
            .also { published = it }
    var version = 0L
        private set
    var picture = FluxPicture.EMPTY
        private set
    private var lastRoot: Matrix4d? = null

    /** 返回是否提交过成员变化或属性写入，供世界放置决定是否需要刷新配对缓存。 */
    fun apply(
        input: FluxPicture,
        root: Matrix4d,
        snap: Boolean = false,
        retire: (Display) -> Unit = {},
        create: (DisplayKind) -> Display,
    ): Boolean {
        if (!snap && input === picture && root == lastRoot && slots.values.all { it.usable }) return false
        // 先完成所有匹配和几何准备，避免回调或参数错误造成半帧写入。
        val sameRoot = root == lastRoot
        var replacement: LinkedHashMap<String, Slot>? = null
        var writes: ArrayList<Write>? = null
        val oldOrder = slots.values.iterator()
        if (slots.size != input.size) replacement = linkedMapOf()
        for ((key, spec) in input.parts) {
            val kind = spec.material.kind
            val old = slots[key]
            val slot = if (old != null && old.usable && old.spec?.material?.kind == kind) {
                old
            } else Slot(create(kind))
            // 稳定结构不重建有序表。首次差异出现时才复制已匹配的前缀。
            if (replacement == null && oldOrder.next() !== slot) {
                replacement = linkedMapOf()
                for (matched in input.parts.keys) {
                    if (matched == key) break
                    replacement[matched] = slots.getValue(matched)
                }
            }
            replacement?.put(key, slot)
            val unchanged = spec == slot.spec
            if (sameRoot && !snap && unchanged) continue
            val matrix = if (sameRoot && spec.matrix == slot.spec?.matrix) {
                checkNotNull(slot.matrix)
            } else Matrix4d(root).mul(spec.matrix)
            val moved = matrix != slot.matrix
            if (moved || snap || !unchanged) {
                val target = if (moved) {
                    val floats = Matrix4f(matrix)
                    require(floats.isFinite) { "Transform overflow: $key" }
                    transformation(floats, if (spec.triangle && !snap) slot.transform else null)
                } else checkNotNull(slot.transform)
                if (writes == null) writes = ArrayList()
                writes.add(Write(slot, spec, matrix, target, snap))
            }
        }
        if (replacement != null) {
            for ((key, old) in slots) if (replacement[key] !== old) retire(old.entity)
        }
        // 失败后旧表仍然公开。已成功的写入保留实际状态，受损对象下次替换。
        val previousRoot = lastRoot
        if (writes != null) {
            lastRoot = null
            for (write in writes) write.commit()
        }
        if (replacement != null) {
            slots = replacement
            published = null
            version++
        }
        picture = input
        lastRoot = if (sameRoot) previousRoot else Matrix4d(root)
        return replacement != null || writes != null
    }

    private class Slot(val entity: Display) {
        var damaged = false
        val usable get() = !damaged && !entity.isRemoved
        var spec: DisplaySpec? = null
        var matrix: Matrix4d? = null
        var transform: Transformation? = null
    }

    private class Write(
        val slot: Slot, val spec: DisplaySpec, val matrix: Matrix4d,
        val target: Transformation, val snap: Boolean,
    ) {
        fun commit() {
            slot.damaged = true
            val entity = slot.entity
            val previous = slot.spec
            if (previous?.billboard != spec.billboard) entity.setBillboardConstraints(spec.billboard)
            when (val material = spec.material) {
                is Material.Text -> (entity as Display.TextDisplay).write(material, previous?.material as? Material.Text)
                is Material.Item -> (entity as Display.ItemDisplay).write(material, previous?.material as? Material.Item)
            }
            val old = slot.transform
            if (old != target || snap) {
                val jump = snap || old == null || old.translation.distanceSquared(target.translation) > 1024f
                entity.setTransformationInterpolationDuration(if (jump) 0 else spec.ticks)
                if (old != target) {
                    entity.setTransformation(target)
                    if (!jump && spec.ticks > 0) entity.setTransformationInterpolationDelay(0)
                }
            } else if (previous?.ticks != spec.ticks) {
                entity.setTransformationInterpolationDuration(spec.ticks)
            }
            slot.matrix = matrix
            slot.transform = target
            slot.spec = spec
            slot.damaged = false
        }
    }
}

private val FULL = Brightness(15, 15)
private val PLANE = Brightness(7, 7)

private fun Display.TextDisplay.write(next: Material.Text, old: Material.Text?) {
    if (old == null) setBrightnessOverride(FULL)
    if (old?.value != next.value) setText(if (next.rich) next.value.detached(registryAccess()) else next.value.copy())
    if (old?.flags != next.flags) setFlags(next.flags)
    if (old?.opacity != next.opacity) setTextOpacity(next.opacity)
    if (old?.background != next.background) setBackgroundColor(next.background)
}

private fun Display.ItemDisplay.write(next: Material.Item, old: Material.Item?) {
    if (old?.plane != next.plane) setBrightnessOverride(if (next.plane) PLANE else null)
    if (old?.context != next.context) setItemTransform(next.context)
    if (old == null || !ItemStack.matches(old.stack, next.stack)) {
        setItemStack(if (next.plane) next.stack.copy() else next.stack.detached(registryAccess()))
    }
}

// 等价分解可能在相邻帧交换 XY 轴，沿用原三角形的旋转连续性修正。
private fun transformation(matrix: Matrix4f, history: Transformation?): Transformation {
    val result = Transformation(matrix)
    if (history == null) return result
    val delta = Quaternionf(history.rightRotation).difference(Quaternionf(result.rightRotation)).getEulerAnglesXYZ(Vector3f())
    if (abs(delta.z) < PI / 4) return result
    val angle = (PI / 2).toFloat() * sign(delta.z)
    val left = Quaternionf(result.leftRotation).rotateZ(-angle)
    val scale = Vector3f(result.scale).apply { set(y, x, z) }
    val right = Quaternionf(result.rightRotation).rotateZ(angle)
    return Transformation(result.translation, left, scale, right)
}
