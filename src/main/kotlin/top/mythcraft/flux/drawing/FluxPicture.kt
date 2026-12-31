package top.mythcraft.flux.drawing

import com.mojang.serialization.Codec
import net.minecraft.core.HolderLookup
import net.minecraft.core.component.DataComponents
import net.minecraft.core.component.TypedDataComponent
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.NbtOps
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.ComponentSerialization
import net.minecraft.util.Brightness
import net.minecraft.world.entity.Display
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.item.ItemStack
import org.joml.Matrix4d

/**
 * 可在多个放置间共享的局部图形，不持有实体和插值历史。
 * 收集时复制富文本和物品栈覆盖的原版持久组件。第三方组件、非持久组件及物品原型值
 * 可能共享引用，调用方须在图形及其使用者存续期间保持这些值不可变。
 */
class FluxPicture internal constructor(internal val parts: Map<String, DisplaySpec>) {
    val size get() = parts.size
    internal val followsPosition = parts.values.any { it.billboard != Display.BillboardConstraints.FIXED }

    internal companion object {
        val EMPTY = FluxPicture(emptyMap())
    }
}

internal data class DisplaySpec(
    val matrix: Matrix4d,
    val material: Material,
    val billboard: Display.BillboardConstraints,
    val ticks: Int,
    val brightnessOverride: Brightness?,
    val triangle: Boolean = false,
)

internal sealed interface Material {
    val kind: DisplayKind

    data class Text(
        val value: Component,
        val background: Int,
        val flags: Byte,
        val opacity: Byte = -1,
        val rich: Boolean = false,
    ) : Material {
        override val kind get() = DisplayKind.TEXT
    }

    class Item(val stack: ItemStack, val context: ItemDisplayContext, val plane: Boolean = false) : Material {
        override val kind get() = DisplayKind.ITEM

        override fun equals(other: Any?) = this === other ||
            (other is Item && plane == other.plane && context == other.context && ItemStack.matches(stack, other.stack))

        override fun hashCode() = 31 * (31 * context.hashCode() + plane.hashCode()) +
            ItemStack.hashItemAndComponents(stack)
    }
}

// 仅富文本走 codec，普通文字和矩形不需要序列化。copy() 会共享子组件。
internal fun Component.detached(lookup: HolderLookup.Provider?): Component =
    ComponentSerialization.CODEC.copyValue(this, lookup)

private fun <T : Any> Codec<T>.copyValue(value: T, lookup: HolderLookup.Provider?): T {
    val ops = lookup?.createSerializationContext(NbtOps.INSTANCE) ?: NbtOps.INSTANCE
    val encoded = encodeStart(ops, value).getOrThrow()
    return parse(ops, encoded).getOrThrow()
}

// 保留原版栈的移除项和非持久组件。只复制相对物品原型覆盖的原版持久值。
internal fun ItemStack.detached(lookup: HolderLookup.Provider?): ItemStack {
    if (isEmpty) return ItemStack.EMPTY
    val result = copy()
    val patch = componentsPatch
    if (!patch.isEmpty) {
        for (component in patch.split().added()) result.copyComponent(component, lookup)
    }
    return result
}

private fun <T : Any> ItemStack.copyComponent(component: TypedDataComponent<T>, lookup: HolderLookup.Provider?) {
    val type = component.type()
    if (type === DataComponents.ITEM_MODEL) return // Identifier 不可变
    if (BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type)?.namespace != "minecraft") return
    val codec = type.codec() ?: return
    set(type, codec.copyValue(component.value(), lookup))
}
