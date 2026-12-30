# Flux 2.0 设计提案与独立审查任务

**状态　待审查，未实施。** 请先审查设计和已有实现，第一轮保持仓库原状。可以否决本提案、缩减接口或给出更简单的实现。不要把下文的类名、伪代码和优化候选当成已确定的需求。

## 1. 要解决什么

一个竞技场 Mod 曾在 16 对 16 的战斗中为每位玩家画一条由 12 个 Display 组成的头顶血条。追踪同一玩家的观众看到相同内容，血条随玩家移动，使用宿主的默认追踪范围。开发者观察到严重卡顿，排查指向 Flux。这里没有那一局的完整采样、调用代码和客户端记录，具体瓶颈仍待复现。

HGWar 目前没有这套血条。它提供了另一批真实用例，包括玩家专属的边界、AR、复活提示和多人可见的世界特效。两类负载都需要覆盖。

本次建议保留三种用法。前两种由 Flux 管理世界实体，第三种只提供绘制结果。

| 用法 | 谁决定接收者 | 绘制与生存期 | 例子 |
| --- | --- | --- | --- |
| 私人场景 | 业务指定单个玩家，原版检查可追踪性 | 每位观众一份，按 Tick 声明 | 边界、个人投影 |
| 共享世界场景 | 业务指定组，组内仍受原版追踪条件限制 | 每组每世界一份，按 Tick 声明 | 固定标记、同内容的公共特效 |
| 独立绘制 | 使用绘制结果的外部 Mod | 调用时更新，可长期持有 | 独立制作一组血条形状 |

**核心决策**　保留共享世界场景。把形状绘制从场景管理中分离，允许业务取得未加入世界的原版 Display。本轮设计到绘制结果交付为止。实体挂载、虚拟实体、外部网络同步及其依赖选型全部留待以后讨论，均不作为本轮验收条件。

### 给审查者的首要问题

1. 为了复用绘制能力，最小需要公开什么？比较直接写入调用方提供的 Display、返回一组稳定的 Display、只在业务侧实现血条三种方案。分别计算谁负责节点匹配、组成员变化和释放。
2. 从 `main` 提取绘制逻辑和从 `perf/shared-scenes` 收缩实现，哪条路径更容易保住观众隔离、实体清理与可测试性？列出值得移植的行为和可以删除的状态。
3. 主动寻找会让下图失效的反例。尤其检查新观众首帧、同一 Tick 内换组、绘制对象身份变化、世界切换和销毁重入。

## 2. 两张图看清边界

### 2.1 当前 main · dc4f2fe

```mermaid
flowchart TD
    M["业务 Mod 每 Tick 按观众声明"] --> S["FluxScene.view"]
    S --> R["按 UUID 保存 CanvasRuntime 和实体池"]
    T["FluxSceneRegistry 在 Tick 末调度"] --> C["FluxScene.render"]
    R --> C
    C --> D["FluxCanvas 收集局部变换和 FluxNode.State"]
    D --> P["FluxDisplayPool.diff 比较节点"]
    P --> Q["FluxCommandBuffer.flush 执行池提交的操作"]
    Q --> E["池创建或复用 Display，写属性、定位、注册可见性"]
    E --> W["新实体加入世界，原版逐实体追踪"]
    W --> F["FluxVisibility 过滤生成和元数据包"]
    F --> V["对应观众"]
```

`FluxScene.kt:52–76,108–135` 与 `scene/backend/FluxDisplayPool.kt:64–85,114–131` 展示了耦合点。业务传进来的是画布回调，池在写入视觉属性后直接将新实体加入世界。`FluxVisibility.kt:57–65` 按维度、实体 ID 和玩家 UUID 过滤。主线没有独立返回图形组的公开入口。GUI 使用容器，运镜使用 Bat，各有生命周期，图中省略这两条独立路径。

### 2.2 拟议设计 · 以箭头表示调用和结果交接

```mermaid
flowchart TD
    A["世界特效或个人画面"] --> S["FluxScene.view / viewShared"]
    B["业务 Mod 主动调用 FluxDrawing.draw"] --> D
    S --> D["共用绘制逻辑，实例状态互相隔离"]
    subgraph Drawing["Flux 绘制职责"]
        D --> C["FluxCanvas 与节点 ID"]
        C --> U["形状展开、局部矩阵、材质、属性差量"]
    end
    U -->|"场景内部使用"| P["场景持有实体池、锚点和观众"]
    P --> W["加入世界，原版逐个追踪 Display"]
    U -->|"独立绘制返回"| L["未加入世界的原版 Display 列表"]
    L --> X["业务 Mod 持有绘制结果，后续用途自定"]
```

两条路径共享代码，各自持有对象。场景路径仍可使用带 `broadcastToPlayer` 的专用 Display 子类和延迟提交。独立路径创建普通 Display。不要把场景池里的实体借给外部，也不要把独立绘制的对象先加入世界再隐藏。图中的绘制职责可以由现有类完成，不要求新增模块或统一后端接口。

### 2.3 已有的共享分支 · 7a4877e

它已经有共享世界场景、原版追踪资格检查、延迟提交、缓存和生命周期防护。上图的独立绘制出口仍需设计。评审时重点检查以下位置，路径相对 `src/main/kotlin/top/mythcraft/flux/`。

| 源码 | 可复用的部分 | 需要重新判断的部分 |
| --- | --- | --- |
| `scene/FluxCanvas.kt:85–202,254–379` | 收集形状、分组路径、矩阵和样式 | 顺序前缀复用、矩阵借用是否值得保留 |
| `scene/backend/FluxDisplayUpdater.kt:46–137`、`FluxTransforms.kt:48–101` | 写入原版同步字段、纯平移、插值、三角形展开 | 仅写变化字段与全量写入的成本差异 |
| `scene/backend/FluxDisplayPool.kt:123–168,232–295` | 节点匹配与属性应用 | 世界注册、锚点、复用和回收应留在场景侧 |
| `scene/FluxScene.kt:69–225,390–540,613–642` | 私人和共享声明、按世界分组、Billboard 锚点修正 | 多套重载、名单编辑预测、回调重入和缓存失效条件 |
| `scene/backend/FluxAudience.kt:31–221,239–287` | 资格撤销、入组快照、等待区块、临时实体存档保护 | 核对每个特殊分支能防止哪一个可复现错误 |

## 3. 独立绘制的最小契约

建议先验证一个返回列表的入口。以下为 **Kotlin 伪代码**。初版只要求能直接取得结果并原地更新，暂不引入订阅、变更事件或外部适配接口。

```kotlin
class FluxDrawing(level: ServerLevel) {
    fun draw(content: FluxCanvas.() -> Unit): List<Display>
}
```

- 一个实例归属一个世界，在服务端线程调用。每次 `draw` 声明完整画面，局部原点为零。无需登记到场景注册表，不安排 Tick、不分配观众名单、不发包、不调用 `addFreshEntity`。静态画面只在变化时重画。动画由业务决定推进时机。
- 用完整节点路径匹配。文字和矩形各生成一个 TextDisplay，物品生成一个 ItemDisplay，三角形保持三片的顺序。分组和变换本身不产生实体。保留字体、材质、亮度、Billboard、局部变换与插值的语义，世界锚点留给场景处理。
- 同路径、同类型、同片数的节点原地更新，保留对象和 UUID。按声明顺序展平为只读成员列表。结构变化后，调用方重新取本次返回值。旧列表的成员序列保持不变，保留的 Display 仍会原地更新。列表引用相等与否不属于 API 保证。
- Flux 写入自己负责的视觉属性，外部不应同时覆写这些字段，否则缓存可能与实际值不符。绘制时不消费 `packDirty()`。若业务确实需要修改相同字段，请评估是否要缩小缓存范围。
- 空画面返回空列表。已删成员不进入世界实体池，也不分配给其他节点。业务放弃绘制对象与返回值后应可被回收。检查是否存在静态注册、持有旧世界的引用或回调泄漏，再判断是否需要显式释放接口。
- 先收集声明，再写入对象。绘制回调抛错、重复完整路径或在同一实例嵌套绘制时拒绝本次声明，保留上次成功画面。属性写入中途失败另测，不能假定已修改的原版对象会自动回滚。初版可要求调用方丢弃该实例并重建，先评估是否需要更强保证。

### 一个可验证的例子

```kotlin
val drawing = FluxDrawing(level)
fun redraw(hp: Int) = drawing.draw {
    rect("background", 2f, 0.2f, BLACK)
    rect("fill", 2f * hp / 20f, 0.2f, RED)
    text("label", "$hp / 20") { y = 0.3 }
}
val before = redraw(15)
val after = redraw(12)
```

示例省略颜色定义，只画三个部件。验证两次结果均为三个相同的对象，填充宽度由 1.5 变成 1.2，文字更新，背景不重写。要比较前后的数值，须在第二次调用前保存字段值，因为两份列表指向同一批对象。再增加一个图标、去掉文字、改变节点顺序、将同一 ID 从矩形改成物品，核对成员、顺序和类型。全过程检查世界实体索引、追踪表和场景注册表没有新增记录。

**需要挑战的取舍**　世界场景已有延迟提交和实体池。不要为了让两条路径看起来一致，就让每个场景每帧额外生成一个列表，或者在用户绘制回调中立即修改世界。先共用节点描述、形状展开和属性写入。只有两条路径对身份、失败和回收的要求一致时，才合并更多状态管理代码。

## 4. 私人和共享世界场景

以下是希望保留的语义。可以破坏旧 API 并要求调用方重新编译，具体签名允许调整。

```kotlin
fun view(
    viewer: ServerPlayer, screenCenter: Vec3, orientation: Matrix4d,
    revision: Long? = null, content: FluxCanvas.() -> Unit
)
fun viewShared(
    viewers: Collection<ServerPlayer>, screenCenter: Vec3, orientation: Matrix4d,
    groupId: String = "", revision: Long? = null, content: FluxCanvas.() -> Unit
)
```

- 私人画布按玩家隔离。共享按场景实例、组名、世界划分。同组同一世界只执行一次绘制，成员共用一组真实实体。共享内容不能依赖某个观察者的视角、语言或权限。组名单只给出可见资格，原版仍检查距离、区块和追踪状态。
- 每 Tick 声明完整名单。进入绘制前同组最后一次声明生效，缺席或空名单释放旧组。仍有观众的空画面只撤下节点，另测闲置池释放期限。保留 `removeViewer` 和幂等 `destroy`，已排队的工作不能复活销毁对象。
- `revision = null` 时执行绘制。版本不变也要检查世界、中心、朝向、锚点和实体丢失。命中缓存可以省掉业务绘制，但不能省掉换组、补配对与回收。内容依赖业务状态时由调用方更新版本。若无实际收益，优先删掉版本缓存。
- 迁移共享分支的集合版 `view` 到 `viewShared`，旧的组名首参数改为 `groupId`，`viewCached` 合并到 `revision`。核对 Kotlin 位置传参、函数引用及 Java 调用。`main` 的私人尾随 lambda 尽量保持原写法。

### 从哪里减复杂度

| 候选 | 更简单的做法 | 推翻建议的证据 |
| --- | --- | --- |
| 名单比较 | 按世界、UUID 和当前玩家对象单次建立名单，复用容器，去掉编辑位置猜测和乱序修补 | 同一负载下稳定大组或小组出现可复现的明显退化 |
| 注册表与重入 | 分开业务声明、绘制、提交。绘制或提交时拒绝再次声明场景，仍允许撤销和销毁 | 现有业务依赖同帧唤醒，或出现额外一 Tick 的可见延迟 |
| 节点和矩阵复用 | 先保留节点 ID 匹配、变化字段更新与局部工作矩阵。单独比较前缀复用、全局矩阵池开关 | 关闭某项后，典型负载的分配、停顿或帧耗时明显增加 |
| 闲置实体 | 保留同帧复用，先比较跨帧上限 0 与 128，再决定是否需要中间值 | 频繁伸缩场景的生成销毁和包量，或持续空画布的滞留成本 |
| GUI、相机与 Mixin | 本轮不连带重写 GUI 和运镜。逐项核对生产保护与对应失败用例 | 若移除某个保护导致物品丢失、乘客存档损坏、追踪残留或相机回调重复，应保留行为 |

优先检查 `FluxRosterUpdate`、`RegistryCursorChecks`、`HandoffChecks`、`IteratorPrivateChecks`、`RestoreViewsChecks`。允许明确取消非常规重入语义，但要保留其中观众隔离和资源释放的断言。新名单读取失败时不得发布部分权限。换组先撤销离开者，再提交画面并刷新原版配对快照，最后接纳新成员。纯乱序不能触发额外生成、移除或内容更新。

## 5. 先核实已有风险

以下是 `7a4877e` 的历史证据。日志在本机 `artifacts/Flux-perf/finish/`，可能没有随仓库分发。`finalA.build.json` 指向该提交，`flux-1.2.0-perf.1.shared.jar` 的 SHA-256 为 `1b17dd6ce72ac71cff69934f9798e153895ca069c632df495ae1507533d54b37`。没有证据时标注未复核。

### 已记录的组合失败

`build-finalA-unit.log:131` 记录 31 项单测成功。`life.log` 有 9 项专项通过，包含 `unload` 和 `unloadRiders`，两者的 `missing` 与 `remaining` 都为零。`views.log:590–595` 在 13 项通过后出现 `Pairing mismatch at 0`，栈顶是 `TriangleMotionChecks.verify:161`。另一次 `motion.log:532–535` 中 `motion,cache,cursor` 通过。较短序列通过仍然无法解释原失败。

按原顺序复核以下序列，同时用 `restoreRespawn,rosterRespawn,motion` 尝试缩小范围。

```text
iteratorPrivate,restoreViews,delta,deltaIdentity,restoreRespawn,rosterRespawn,rosterTransfer,guiIsolation,guiFrame,guiRespawn,guiTransfer,equivalence,equivalenceOrder,motion
```

可检验的猜想是测试保存了旧玩家对象。`FluxServerTest.kt:234–248` 提前创建 motion 用例，`TriangleMotionChecks.kt:80,134` 捕获并重用玩家实例。`RestoreViewsChecks.kt:127` 和 `RosterRespawnChecks.kt:73` 会触发重生。检查每次声明的对象身份、移除状态、服务器实体 ID 和每个连接收到的 ID。对照延迟构造测试的结果，不能通过放宽配对断言或让生产代码接收旧玩家来消除失败。

### 容易因简化而破坏的行为

| 情形 | 需要验证的结果 |
| --- | --- |
| 同 Tick 换组、离线、重生、换世界、区块待发送、追踪边缘 | 离开者不会收到后续内容，新人首帧没有旧文字、旧物品或错位。相同 UUID 和实体 ID 仍可能对应不同对象 |
| 生成到一半失败、提交时销毁、首个或中间实体移除抛错 | 确认其他成员仍能清理，核对实体索引、实际配对和池引用。`FluxDisplayPool.kt:212–222` 与 `FluxCommandBuffer.kt:24–32` 的异常隔离粒度是待验证风险 |
| 区块卸载和重载、普通乘客、玩家载具保存 | 临时实体不落盘，普通乘客子树保留。核对 `FluxAudience`、`CinematicCamera`、`ServerPlayerVehicleSaveMixin` 和 `TrackedEntityRemovalMixin`，避免全局改变原版实体 |
| 正常关服、异常中断后重新加载 | 单独验证 `shutdownLifecycle` 的退出结果。异常中断仅在隔离的一次性测试世界中验证，保存后记录普通对照与临时 UUID，重启先禁用重绘，普通对照恢复且临时实体不恢复 |
| 长期空画面、缺席、最后一人离开、重复销毁 | 区分活跃、闲置、待清理和无主实体，检查最终数量及回收时间。不同退出条件单独计时 |

旧存档中历史遗留的孤儿实体由管理员处理。本轮只追踪测试新生成的对象，不增加启动扫描、清理命令、持久标记或全局归属表。

## 6. 用什么负载判断值不值得做

### 16 对 16 血条

按 32 名玩家互相可追踪、排除本人、每人固定 12 个部件计算。私人绘制的理论活跃 Display 数为 **32 × 31 × 12 = 11,904**。每个目标独立一个共享组时为 **32 × 12 = 384**。两种方案中每个客户端仍可能看到 **31 × 12 = 372** 个 Display。以上是模型，不代表历史战斗的实测数量、网络包缩减比例或 MSPT 提升。

1. 用同一份移动轨迹、视距、观察者名单和血量事件比较私人世界场景与共享世界场景。固定视角规则、插值、部件和画面。分别看静止、全员移动但不掉血、集中扣血、频繁进出追踪范围和重生。移动中的世界实体仍需定位，不能预设跟随开销为零。
2. 单独测试独立绘制的首次创建、重复绘制、少量属性变化、结构变化与不调用时的成本。它不承担入世、追踪和发包，不能拿它的耗时与完整世界场景直接比较。
3. 对每名观察者核对可见集合、画面、更新时机和包序列，再记录整 Tick P50/P95/P99、绘制与提交耗时、分配、GC、世界实体与追踪关系数量、生成和元数据包量。真实客户端另验帧率、插值和裁剪。

### HGWar 回归场景

目录相对 `hg-war/hgwar/src/main/kotlin/me/noryea/hgwar/`。该项目内嵌 Flux，版本为 MC 1.21.11。本次只用作源码用例，回移另评。

- `game/core/BorderVisualizer.kt`、`arena/effect/ArenaCeilingVisualizer.kt` 检验私人裁剪、透明度、插值、移动重锚和持续空画面。
- `accessories/effects/events/ar/ARSystem.kt` 及 `ARTagRenderer.kt` 检验视角和语言差异。对照不同 Tick 监听器注册顺序，测量声明到可见的延迟。
- `game/active/participant/death/RespawnOverlay.kt` 与同目录 `RespawnSession.kt` 检验倒计时、目标与确认状态变化能否正确使缓存失效。
- `arena/effect/OrbitalStrikeRenderer.kt` 和 `arena/core/respawn/RespawnVfx.kt` 检验共享的适用边界。距起点或终点任一不超过 256 格的观众可能无法追踪同一锚点。先证实两端和低视距下的可见性，再考虑共享。

## 7. 如何复核与交付审查意见

仓库位于 `D:\minecraft\mods-develop\Flux`，相邻目录为 `hg-war`。当前工作树检出 `main`，共享分支通过 Git 对象读取即可。若分支已前进，先说明差异。

| 引用 | 固定提交 |
| --- | --- |
| Flux `main` | `dc4f2fe3930b7d00e8f2f45d07b8a132fa365304` |
| Flux `perf/shared-scenes`，MC 26.4 | `7a4877e8908b3eb06d3ad350b31bdd2b9453b042` |
| Flux `perf/compact-pools`，生产代码只改闲置上限 | `eb39db0370218ec13cd7e70ee62fe1ec40c6da8d` |
| HGWar `main` | `8d803ec7ba60502aa90037e02c752dbe1d1d16fa` |

```powershell
git status -sb
git diff --stat dc4f2fe 7a4877e -- src/main
git diff 7a4877e eb39db0 -- src/main
$s = 'src/main/kotlin/top/mythcraft/flux/scene'
$t = 'src/gametest/kotlin/top/mythcraft/flux/test'
git show "dc4f2fe:$s/backend/FluxDisplayPool.kt"
git show "7a4877e:$s/FluxScene.kt"
git show "7a4877e:$s/backend/FluxDisplayUpdater.kt"
git show "7a4877e:$s/backend/FluxAudience.kt"
git show "7a4877e:$t/TriangleMotionChecks.kt"
git show 7a4877e:docs/architecture.md
git show 7a4877e:benchmarks/README.md
```

第一轮以源码和已有记录为依据。若后续实施，先复现已知失败并固定等价性检查，再分开评估绘制提取、名单与调度简化、缓存和池策略。正式性能对照以 `7a4877e` 与候选为主，`main` 提供等价私人场景参考。遵循该分支 `benchmarks/README.md` 和当前机器协调流程，独占正式对照，独立 JVM 先 A/A 再 AB/BA，一次只变一个因素。

**希望收到的审查结果**　按严重程度列出源码位置、触发方式、影响、最小修改和能证伪结论的测试。分开标注日志已观察、源码可推导、尚待实测。最后给出建议保留、删除、推迟的功能，以及最小一批可独立验证的改动。若独立绘制没有充分的业务收益，请明确建议暂缓公开 API，并说明保留哪些内部复用即可。
