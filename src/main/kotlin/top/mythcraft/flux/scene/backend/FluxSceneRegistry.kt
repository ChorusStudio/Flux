package top.mythcraft.flux.scene.backend

import com.mojang.logging.LogUtils
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Display
import top.mythcraft.flux.scene.FluxScene

internal object FluxSceneRegistry {
    private val logger = LogUtils.getLogger()
    private val scenes = linkedSetOf<FluxScene>()
    private val cleanup = ArrayDeque<Display>()
    private var server: MinecraftServer? = null

    fun init() {
        ServerLifecycleEvents.SERVER_STARTING.register { server = it }
        ServerTickEvents.END_SERVER_TICK.register { tick() }
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            for (scene in scenes) scene.disconnect(handler.player)
        }
        ServerWorldEvents.UNLOAD.register { _, level ->
            for (scene in scenes) scene.unload(level)
        }
        ServerLifecycleEvents.SERVER_STOPPING.register {
            scenes.toList().forEach { it.close() }
            server = null
            drain()
        }
        ServerLifecycleEvents.SERVER_STOPPED.register {
            drain()
            cleanup.clear()
        }
    }

    fun owns(level: ServerLevel) = level.server === server
    fun onThread() = server?.isSameThread == true

    fun register(scene: FluxScene) {
        check(server?.isSameThread == true) { "Create FluxScene on the running server thread" }
        scenes.add(scene)
    }

    fun unregister(scene: FluxScene) {
        scenes.remove(scene)
    }

    fun discardLater(display: Display) {
        (display as RestrictedDisplay).revoke()
        if (!display.isRemoved) cleanup.addLast(display)
    }

    internal fun drain() {
        repeat(cleanup.size) {
            val entity = cleanup.removeFirst()
            try {
                if (!entity.isRemoved) entity.discard()
            } catch (error: Exception) {
                cleanup.addLast(entity)
                logger.error("Failed to remove Flux display ${entity.id}", error)
            }
        }
    }

    private fun tick() {
        val current = scenes.toList()
        current.forEach { it.freeze() }
        try {
            drain()
            for (scene in current) scene.render()
        } finally {
            drain()
        }
    }
}
