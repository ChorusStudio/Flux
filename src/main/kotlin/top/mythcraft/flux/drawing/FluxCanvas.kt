package top.mythcraft.flux.drawing

import net.minecraft.core.HolderLookup
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FontDescription
import net.minecraft.world.entity.Display.TextDisplay
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.item.ItemStack
import org.joml.Matrix4d
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.experimental.or
import kotlin.math.tan

/** 一轮声明的收集器。坐标以格为单位，右、上、朝向观察者为正方向。 */
@FluxDsl
class FluxCanvas internal constructor(private val lookup: HolderLookup.Provider? = null) {
    private val parts = linkedMapOf<String, DisplaySpec>()
    private val names = hashSetOf<String>()
    private var prefix = ""
    private var matrix = Matrix4d()
    private var font: FontDescription.Resource? = null
    private var depth = 0.0
    private var step = 0f
    private var active = true

    internal fun collect(block: FluxCanvas.() -> Unit): FluxPicture = try {
        block()
        FluxPicture(parts)
    } finally {
        active = false
    }

    private fun claim(id: String): String {
        check(active) { "Canvas scope expired" }
        val key = prefix + id
        require(id.isNotBlank() && '/' !in id && '#' !in id) { "Invalid segment: $key" }
        require(names.add(key)) { "Duplicate key: $key" }
        return key
    }

    fun group(id: String, block: FluxCanvas.() -> Unit) {
        val oldPrefix = prefix
        val oldMatrix = matrix
        val oldStep = step
        val oldFont = font
        prefix = claim(id) + "/"
        matrix = Matrix4d(matrix)
        try {
            block()
        } finally {
            prefix = oldPrefix
            matrix = oldMatrix
            step = oldStep
            font = oldFont
        }
    }

    fun font(font: FontDescription.Resource) {
        check(active) { "Canvas scope expired" }
        this.font = font
    }

    fun font(font: FontDescription.Resource, block: FluxCanvas.() -> Unit) {
        val old = this.font
        font(font)
        try {
            block()
        } finally {
            this.font = old
        }
    }

    fun zStep(step: Float) {
        check(active) { "Canvas scope expired" }
        require(step.isFinite()) { "Invalid zStep=$step at ${prefix.ifEmpty { "<root>" }}, expected finite value" }
        this.step = step
    }

    fun transform(block: TransformScope.() -> Unit) {
        check(active) { "Canvas scope expired" }
        matrix = TransformScope(Matrix4d(matrix)).finish(prefix, block)
    }

    private fun next(): Matrix4d {
        val result = Matrix4d(matrix).translate(0.0, 0.0, depth)
        depth += step
        return result
    }

    private fun local(style: PositionedStyle) = next().translate(style.x, style.y, style.z)

    private fun DisplayStyle.spec(matrix: Matrix4d, material: Material, triangle: Boolean = false) =
        DisplaySpec(matrix, material, billboard, interpolationTicks, brightnessOverride, triangle)

    private fun put(key: String, spec: DisplaySpec) {
        check(active) { "Canvas scope expired" }
        require(spec.matrix.isFinite) { "Non-finite geometry at $key" }
        require(spec.ticks >= 0) { "Invalid interpolationTicks=${spec.ticks} at $key, expected >= 0" }
        spec.brightnessOverride?.let {
            require(it.block() in 0..15 && it.sky() in 0..15) {
                "Invalid brightness=$it at $key, expected 0..15"
            }
        }
        parts[key] = spec
    }

    fun draw(id: String, picture: FluxPicture, transform: TransformScope.() -> Unit = {}) {
        val key = claim(id)
        val base = TransformScope(next()).finish(key, transform)
        for ((child, spec) in picture.parts) {
            put("$key/$child", spec.copy(matrix = Matrix4d(base).mul(spec.matrix)))
        }
    }

    fun text(id: String, text: String, init: TextStyle.() -> Unit = {}) =
        label(claim(id), Component.literal(text), false, TextStyle().apply(init))

    fun textDisplay(id: String, text: Component, init: TextStyle.() -> Unit = {}) =
        label(claim(id), text.detached(lookup), true, TextStyle().apply(init))

    private fun label(key: String, text: Component, rich: Boolean, style: TextStyle) {
        require(style.opacity in 0..255) { "Invalid opacity=${style.opacity} at $key, expected 0..255" }
        val value = text.copy()
        val fallback = font
        if (fallback != null) value.withStyle { it.applyTo(net.minecraft.network.chat.Style.EMPTY.withFont(fallback)) }
        style.font?.let { selected -> value.withStyle { it.withFont(selected) } }
        var flags: Byte = when (style.align) {
            TextAlign.LEFT -> TextDisplay.FLAG_ALIGN_LEFT
            TextAlign.RIGHT -> TextDisplay.FLAG_ALIGN_RIGHT
            TextAlign.CENTER -> 0
        }
        if (style.shadow) flags = flags or TextDisplay.FLAG_SHADOW
        if (style.seeThrough) flags = flags or TextDisplay.FLAG_SEE_THROUGH
        val material = Material.Text(value, style.background.toArgb(), flags, style.opacity.toByte(), rich)
        put(key, style.spec(local(style).scale(style.scale.toDouble()), material))
    }

    fun itemDisplay(id: String, item: ItemStack, init: ItemStyle.() -> Unit = {}) {
        val key = claim(id)
        val style = ItemStyle().apply(init)
        val material = Material.Item(item.detached(lookup), style.displayContext)
        put(key, style.spec(local(style).scale(style.scale.toDouble()), material))
    }

    private fun PositionedStyle.plane(key: String, width: Float, height: Float): Matrix4d {
        require(width > 0 && width.isFinite()) { "Invalid width=$width at $key, expected positive finite value" }
        require(height > 0 && height.isFinite()) { "Invalid height=$height at $key, expected positive finite value" }
        return this@FluxCanvas.local(this).scale(width.toDouble(), height.toDouble(), 1.0)
    }

    fun itemPlane(id: String, width: Float, height: Float, color: FluxColor, init: PlaneStyle.() -> Unit = {}) {
        val key = claim(id)
        val style = PlaneStyle().apply(init)
        require(style.opacity in 0..255) { "Invalid opacity=${style.opacity} at $key, expected 0..255" }
        val local = style.plane(key, width, height).translate(0.5, 0.5, 0.0)
        val stack = FluxPlaneMaterial.getBakedUIItemStack(color, style.opacity)
        put(key, style.spec(local, Material.Item(stack, ItemDisplayContext.FIXED, true)))
    }

    fun rect(id: String, width: Float, height: Float, color: FluxColor, init: RectStyle.() -> Unit = {}) {
        val key = claim(id)
        val style = RectStyle().apply(init)
        val local = style.plane(key, width, height).mul(FluxPlaneMaterial.UNIT_SQUARE)
        put(key, style.spec(local, fill(color, style.seeThrough)))
    }

    fun topLeftRect(
        id: String,
        x: Double,
        y: Double,
        width: Float,
        height: Float,
        color: FluxColor,
        init: RectStyle.() -> Unit = {},
    ) = rect(id, width, height, color) {
        init()
        this.x += x
        this.y += y - height
    }

    fun triangle(
        id: String,
        p1: Vector3dc,
        p2: Vector3dc,
        p3: Vector3dc,
        color: FluxColor,
        init: TriangleStyle.() -> Unit = {},
    ) {
        val key = claim(id)
        val style = TriangleStyle().apply(init)
        val x = Vector3d(p2).sub(p1)
        val y = Vector3d(p3).sub(p1)
        val normal = Vector3d(x).cross(y)
        require(normal.lengthSquared() > 0.0 && normal.lengthSquared().isFinite()) { "Degenerate triangle: $key" }
        normal.normalize()
        // 两条边直接构成仿射基，保留剪切，避免分解再重组。
        val base = next().mul(
            Matrix4d(
                x.x, x.y, x.z, 0.0,
                y.x, y.y, y.z, 0.0,
                normal.x, normal.y, normal.z, 0.0,
                p1.x(), p1.y(), p1.z(), 1.0,
            )
        )
        val material = fill(color, style.seeThrough)
        for ((i, unit) in FluxPlaneMaterial.UNIT_TRIANGLES.withIndex()) {
            val local = Matrix4d(base).translate(0.0, 0.0, (i - 1) * 0.001).mul(unit)
            put("$key#$i", style.spec(local, material, triangle = true))
        }
    }
}

private fun fill(color: FluxColor, through: Boolean) =
    Material.Text(Component.literal(" "), color.toArgb(), if (through) TextDisplay.FLAG_SEE_THROUGH else 0)

@FluxDsl
class TransformScope internal constructor(private var target: Matrix4d?) {
    private val matrix get() = checkNotNull(target) { "Transform scope expired" }

    internal fun finish(path: String, block: TransformScope.() -> Unit): Matrix4d = try {
        block()
        matrix.also { require(it.isFinite) { "Non-finite transform at ${path.ifEmpty { "<root>" }}" } }
    } finally {
        target = null
    }

    fun translate(x: Float, y: Float, z: Float) = translate(x.toDouble(), y.toDouble(), z.toDouble())
    fun translate(x: Double, y: Double, z: Double) {
        matrix.translate(x, y, z)
    }
    fun rotateX(degrees: Float) {
        matrix.rotateX(Math.toRadians(degrees.toDouble()))
    }
    fun rotateY(degrees: Float) {
        matrix.rotateY(Math.toRadians(degrees.toDouble()))
    }
    fun rotateZ(degrees: Float) {
        matrix.rotateZ(Math.toRadians(degrees.toDouble()))
    }
    fun scale(x: Float, y: Float, z: Float) {
        matrix.scale(x.toDouble(), y.toDouble(), z.toDouble())
    }
    fun skew(angleX: Float, angleY: Float) {
        val x = tan(Math.toRadians(angleX.toDouble()))
        val y = tan(Math.toRadians(angleY.toDouble()))
        matrix.mul(FluxPlaneMaterial.getShearMatrix(y, 0.0, x, 0.0, 0.0, 0.0))
    }
}
