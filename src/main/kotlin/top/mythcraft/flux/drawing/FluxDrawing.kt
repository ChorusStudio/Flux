package top.mythcraft.flux.drawing

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.EntityTypes
import org.joml.Matrix4d
import top.mythcraft.flux.Flux

/** 同步、全量声明。调用方负责先解绑外部消费者再关闭。 */
class FluxDrawing(level: ServerLevel) : AutoCloseable {
    private val runtime = DrawingRuntime()
    private var world: ServerLevel? = level
    private var drawing = false
    private val identity = Matrix4d()

    init {
        check(level.server.isSameThread) { "Drawing requires the server thread" }
    }

    private fun checkThread() {
        check(world?.server?.isSameThread != false) { "Drawing requires the server thread" }
    }

    val level get() = checkNotNull(world) { "Drawing closed" }.also { checkThread() }
    val isClosed get() = world == null

    /** 结构快照。成员为只读借用的原版模板，后续绘制可能原地更新它们。 */
    val displays: Map<String, Display> get() {
        checkThread()
        return runtime.displays
    }

    /** 成功提交时，有序键或 Display 引用变化则加一。属性变化不递增，仅在同一 Drawing 内比较。 */
    val structureVersion: Long get() {
        checkThread()
        return runtime.version
    }

    fun draw(block: FluxCanvas.() -> Unit) = update { Flux.picture(level.registryAccess(), block) }
    fun draw(picture: FluxPicture) = update { picture }
    fun clear() = draw(FluxPicture.EMPTY)

    /** 最近一次成功提交的局部图形。与 [displays] 不同，它不会随模板原地更新。 */
    fun snapshot(): FluxPicture {
        check(!isClosed) { "Drawing closed" }
        checkThread()
        return runtime.picture
    }

    private inline fun update(collect: () -> FluxPicture) {
        val current = level
        check(!drawing) { "Reentrant drawing" }
        drawing = true
        try {
            runtime.apply(collect(), identity) { kind ->
                when (kind) {
                    DisplayKind.TEXT -> Display.TextDisplay(EntityTypes.TEXT_DISPLAY, current)
                    DisplayKind.ITEM -> Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, current)
                }
            }
        } finally {
            drawing = false
        }
    }

    override fun close() {
        if (isClosed) return
        clear()
        world = null
    }
}
