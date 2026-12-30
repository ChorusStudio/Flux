package top.mythcraft.flux.scene.backend

import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.EntityTypes
import java.util.UUID

// 观众由池管理，实体重载后无法恢复运行时的可见性，因此不随区块保存。
internal class FluxTextDisplay(level: ServerLevel, private val viewers: Set<UUID>) :
    Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level) {
    override fun broadcastToPlayer(player: ServerPlayer): Boolean =
        player.uuid in viewers && super.broadcastToPlayer(player)

    override fun shouldBeSaved(): Boolean = false
}

internal class FluxItemDisplay(level: ServerLevel, private val viewers: Set<UUID>) :
    Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level) {
    override fun broadcastToPlayer(player: ServerPlayer): Boolean =
        player.uuid in viewers && super.broadcastToPlayer(player)

    override fun shouldBeSaved(): Boolean = false
}
