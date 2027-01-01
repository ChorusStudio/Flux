package top.mythcraft.flux.scene.backend

import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.EntityTypes
import java.util.UUID

/** 原版重生可复用连接。授权同时绑定声明时的玩家对象、连接和世界。 */
internal class Viewer(val player: ServerPlayer) {
    val level = player.level()
    private val connection = player.connection
    val id = player.uuid

    fun matches(candidate: ServerPlayer): Boolean =
        candidate === player && candidate.connection === connection && candidate.level() === level

    fun current(): Boolean = matches(player) && !player.isRemoved && connection.isAcceptingMessages &&
        level.server.playerList.getPlayer(id) === player
}

internal typealias Audience = MutableMap<UUID, Viewer>

internal interface RestrictedDisplay {
    fun revoke()
}

internal class FluxTextDisplay(level: ServerLevel, private var viewers: Audience?) :
    Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level), RestrictedDisplay {
    override fun broadcastToPlayer(player: ServerPlayer): Boolean =
        player.level() === level() && viewers?.get(player.uuid)?.matches(player) == true && super.broadcastToPlayer(
            player
        )

    override fun revoke() {
        viewers = null
    }

    override fun shouldBeSaved(): Boolean = false
}

internal class FluxItemDisplay(level: ServerLevel, private var viewers: Audience?) :
    Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level), RestrictedDisplay {
    override fun broadcastToPlayer(player: ServerPlayer): Boolean =
        player.level() === level() && viewers?.get(player.uuid)?.matches(player) == true && super.broadcastToPlayer(
            player
        )

    override fun revoke() {
        viewers = null
    }

    override fun shouldBeSaved(): Boolean = false
}
