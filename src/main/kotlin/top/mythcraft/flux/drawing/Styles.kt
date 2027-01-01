package top.mythcraft.flux.drawing

import net.minecraft.network.chat.FontDescription
import net.minecraft.util.Brightness
import net.minecraft.world.entity.Display
import net.minecraft.world.item.ItemDisplayContext

@DslMarker
annotation class FluxDsl

enum class TextAlign { LEFT, CENTER, RIGHT }

@FluxDsl
sealed class DisplayStyle(defaultBrightness: Brightness? = Brightness.FULL_BRIGHT) {
    var billboard = Display.BillboardConstraints.FIXED
    var interpolationTicks = 0

    /** null 使用实体锚点的环境光，锚点可能与变换后的图元位置不同。 */
    var brightnessOverride: Brightness? = defaultBrightness

    /** 设置为 false 会清除自定义亮度，恢复环境光。 */
    var fullBright: Boolean
        get() = brightnessOverride == Brightness.FULL_BRIGHT
        set(value) {
            brightnessOverride = if (value) Brightness.FULL_BRIGHT else null
        }
}

sealed class PositionedStyle(defaultBrightness: Brightness? = Brightness.FULL_BRIGHT) :
    DisplayStyle(defaultBrightness) {
    var x = 0.0
    var y = 0.0
    var z = 0.0
}

class TextStyle internal constructor() : PositionedStyle() {
    var scale = 0.45f
    var font: FontDescription.Resource? = null
    var opacity = 255
    var align = TextAlign.CENTER
    var background = FluxColor(0, 0, 0, 0)
    var seeThrough = false
    var shadow = false
}

class RectStyle internal constructor() : PositionedStyle() {
    var seeThrough = false
}

class TriangleStyle internal constructor() : DisplayStyle() {
    var seeThrough = false
}

private val PLANE_BRIGHTNESS = Brightness(7, 7)

class PlaneStyle internal constructor() : PositionedStyle(PLANE_BRIGHTNESS) {
    var opacity = 255
}

class ItemStyle internal constructor() : PositionedStyle(null) {
    var scale = 1f
    var displayContext = ItemDisplayContext.FIXED
}
