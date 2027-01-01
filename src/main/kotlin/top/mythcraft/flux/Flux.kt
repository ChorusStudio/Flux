package top.mythcraft.flux

import net.minecraft.core.HolderLookup
import top.mythcraft.flux.drawing.FluxCanvas
import top.mythcraft.flux.drawing.FluxPicture

object Flux {
    fun picture(block: FluxCanvas.() -> Unit): FluxPicture = FluxCanvas().collect(block)

    /** 含注册表引用的富文本和物品可显式指定编码上下文，结果不保存 lookup。 */
    fun picture(lookup: HolderLookup.Provider, block: FluxCanvas.() -> Unit): FluxPicture =
        FluxCanvas(lookup).collect(block)
}
