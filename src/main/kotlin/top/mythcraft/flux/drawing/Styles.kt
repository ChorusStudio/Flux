package top.mythcraft.flux.drawing

import net.minecraft.network.chat.FontDescription
import net.minecraft.world.entity.Display
import net.minecraft.world.item.ItemDisplayContext

@DslMarker
annotation class FluxDsl

enum class TextAlign { LEFT, CENTER, RIGHT }

@FluxDsl
sealed class DisplayStyle {
    var billboard = Display.BillboardConstraints.FIXED
    var interpolationTicks = 0
}

sealed class PositionedStyle : DisplayStyle() {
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

class PlaneStyle internal constructor() : PositionedStyle() {
    var opacity = 255
}

class ItemStyle internal constructor() : PositionedStyle() {
    var scale = 1f
    var displayContext = ItemDisplayContext.FIXED
}
