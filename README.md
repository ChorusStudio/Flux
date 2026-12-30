# Flux

Flux 是面向 Minecraft Fabric 服务端的声明式渲染库。
它基于 Display 实体、箱子菜单与隐身 Bat，在每 Tick 的声明中描述画面、菜单与运镜；底层负责 diff，并将实体生命周期变更延迟到 `END_SERVER_TICK` 再执行。

独立绘制也可以在服务端同步生成未入世的 Display 模板。模组加载时自动初始化，无需再次调用 `init()`。

Scene 部分衍生自 [FluxUI](https://github.com/wiyuka-owo/FluxUI)，已重写为 Fabric / Kotlin。本库不是 FluxUI 的 drop-in：不提供 `beginWindow`、世界空间射线点击，亦不依赖 Bukkit。

文档：[API](docs/api.md) · [架构说明](docs/architecture.md)

## 特性

* **即时渲染**：在 Tick 循环中声明画面，底层处理 Display 实体的生成、更新、复用与销毁。
* **按观众隔离**：场景支持个人和共享放置；菜单按玩家隔离；每台相机持有各自的任务。
* **观众可见性**：仅指定观众可追踪场景中的 Display，遵循原版追踪距离与区块规则。
* **插值动画**：节点可设置 `interpolationTicks`，使用原版 Display 的 Transformation Interpolation。
* **箱子 GUI**：声明式槽位与点击处理；状态变更后自动重绘。
* **任务式运镜**：以隐身 Bat 为机位，内置飞向、跟随注视、抛物线等任务。

## 环境要求

* **Minecraft**：1.21.11
* **Java**：21
* **构建与验证版本**：Fabric Loader 0.20.1、Fabric API 0.141.7+1.21.11、`fabric-language-kotlin` 1.14.4+kotlin.2.5.0

本分支使用 Loom 1.16.2 和 Mojang 官方映射。在仓库根目录运行 `./gradlew remapJar`，将 `build/libs/flux-2.0.0-dev.1+1.21.11.jar` 放入服务端的 `mods`。下游开发时用 `modImplementation` 引入该制品。

## 集成

将仓库发布到 GitHub（`ChorusStudio/flux`）并打 tag 后，通过 [JitPack](https://jitpack.io) 引入。将 `<tag>` 替换为实际 git tag 或 commit SHA：

[![](https://jitpack.io/v/ChorusStudio/Flux.svg)](https://jitpack.io/#ChorusStudio/Flux)

```kotlin
repositories {
    maven("https://jitpack.io")
}

dependencies {
    modImplementation("com.github.ChorusStudio:flux:<tag>")
    include("com.github.ChorusStudio:flux:<tag>")
}
```

`include` 将库嵌入模组 jar。JitPack 需解析 Loom 发布的 remap 产物；若依赖无法解析，请查看 JitPack 构建日志。亦可不使用 `include`，将 remap jar 放入 `mods`。

`fabric.mod.json`：

```json
"depends": {
  "flux": ">=2.0.0-dev.1 <3.0.0"
}
```

## 快速入门

### 1. 绘制和世界场景

在服务端线程创建 `FluxDrawing`。每次 `draw` 同步声明整幅画，同键同类型的 Display 会原地更新。独立绘制不会生成世界实体。

```kotlin
import top.mythcraft.flux.drawing.FluxDrawing
import top.mythcraft.flux.scene.FluxScene

val bar = FluxDrawing(player.level())
bar.draw { text("hp", "20 / 20") }
val label = bar.displays.getValue("hp")
bar.draw { text("hp", "15 / 20") }
check(bar.displays.getValue("hp") === label)
```

`displays` 中的模板供外部系统只读借用。结构发生变化时按 `structureVersion` 更新绑定，结束后先解绑再调用 `bar.close()`。

场景可以提前创建，第一次有效放置时自动注册。每 Tick 在服务器主线程、Flux 结算前声明需要保留的放置。传入玩家集合可共享实体，传入单个玩家可独立显示。位置和观众由业务提供。

```kotlin
val scene = FluxScene("arena")

fun tick() {
    scene.place("timer", players, center) {
        text("remaining", seconds.toString())
    }
    scene.place("preview", player, previewPosition, bar.snapshot())
}
```

`place` 的绘制块延迟到 Tick 末执行。需要冻结内容可使用 `top.mythcraft.flux.Flux.picture { ... }`。省略声明会撤下放置，整场结束时调用 `scene.close()`。

### 2. 箱子菜单（GUI）

`content` 每一帧都会再次执行。状态须放入 `remember` / `mutableStateOf` / `stateMapOf`（按调用位置记忆，顺序须保持稳定）。写入状态会自动 `requestRender()`。

```kotlin
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import top.mythcraft.flux.gui.FluxGui

class SettingsGui(private val player: ServerPlayer) {
    private val gui = FluxGui(player, Component.literal("Settings"), rows = 3) {
        val enabled = mutableStateOf(true)
        pattern(
            "         ",
            "    B    ",
            "    I    ",
        ) {
            bind('B') {
                button(ItemStack(Items.LIME_DYE)) {
                    left { enabled.value = !enabled.value }
                }
            }
            bind('I') {
                item(ItemStack(if (enabled.value) Items.GREEN_WOOL else Items.RED_WOOL))
            }
        }
    }

    fun open() = gui.open()
}
```

`open()` 幂等。玩家关闭菜单时 `onClose` 触发一次。静态菜单仅在脏标记时渲染；`ticking = true` 时每 Tick 重渲染。

### 3. 运镜（Camera）

构造时仅创建隐身 Bat，不进入世界；spawn / discard 延迟到 `END_SERVER_TICK`。任务在服务端线程推进位姿，须在每 Tick 调用 `camera.tick()`。

```kotlin
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.phys.Vec3
import top.mythcraft.flux.camera.CameraPose
import top.mythcraft.flux.camera.CinematicCamera
import top.mythcraft.flux.camera.task.FlyToTask

class Flyover(private val player: ServerPlayer) {
    private var camera: CinematicCamera? = null

    fun start(hoverPos: Vec3, yaw: Float, pitch: Float) {
        camera = CinematicCamera(player.level(), CameraPose.of(player)).apply {
            onSpawned { c ->
                player.setCamera(c.entity)
                c.execute(FlyToTask(hoverPos, targetYaw = yaw, targetPitch = pitch, durationTicks = 40))
            }
        }
    }

    fun tick() {
        camera?.tick()
    }

    fun stop() {
        if (!player.hasDisconnected()) {
            player.setCamera(null)
        }
        camera?.destroy()
        camera = null
    }
}
```

结束运镜时须 `setCamera(null)`，将视角切回玩家自身。默认实体 tag 为 `flux_camera_bat`。

节点、槽位与运镜任务的参数见 [API](docs/api.md)。`place` / `camera.tick()` 的调用约定，以及实体加入世界的时机，见 [架构说明](docs/architecture.md)。

## 注意事项

1. **组件 / 节点 ID**：场景依赖 id 字符串追踪并复用 Display。同一 `group` 下 id 必须唯一。动态文本应使用固定 id（例如 `text("txt_count", "次数: $n")`），不得将变化的内容作为 id。
2. **释放资源**：整场结束时调用 `FluxScene.close()`。单个玩家退出共享场景时用 `removeViewer`，断线自动处理。相机使用完毕调用 `CinematicCamera.destroy()`。菜单在玩家关闭时自动触发 `onClose`。
3. **place 与 tick**：场景须为每个仍需显示的放置每 Tick 调用 `place`；相机须每 Tick 调用 `camera.tick()`。未调用则分别视为观众离开、任务停止推进。
4. **remember 顺序**：`remember` / `mutableStateOf` 按调用位置记忆，每帧顺序必须稳定。
5. **Z-Fighting**：底层已通过 `zStep` 提供微小偏移，复杂共面内容仍应自行控制 z。
6. **禁止在声明块中修改实体**：场景 `content` 只负责声明。相机的 spawn / discard 须经框架延迟队列。
7. **自定义相机 tag**：`BatCameraMixin` 仅对默认 tag `flux_camera_bat` 取消蝙蝠 AI。传入自定义 tag 时须自行禁用该实体的 AI，否则运镜会被原版行为影响。
8. **还原视角**：`CinematicCamera.destroy()` 会先使乘客离乘再 `discard()`，但不恢复玩家视角。结束运镜时须调用 `player.setCamera(null)`。

## 鸣谢

+ [FluxUI](https://github.com/wiyuka-owo/FluxUI)（MIT，Copyright 2026 wiyuka）：本库 Scene 部分衍生自该项目，实现已重写。完整许可见 `NOTICE`。
+ [TheCymaera](https://github.com/TheCymaera/minecraft-hologram) 提供使用文本展示实体渲染三角形的方案。

## License

Apache License 2.0。衍生自 FluxUI 的部分另见 `NOTICE` 中的 MIT 声明。
