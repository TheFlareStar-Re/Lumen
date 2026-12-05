# Lumen

[English](README.md)

**面向 Minecraft 1.20.1（Forge）的轻量级区域化服务端光照引擎。**

Lumen 使用按区域归属的并行光照引擎替换原版光照管线中的高开销路径，旨在提升运行时光照更新吞吐与世界生成阶段的区块光照速度，同时保证内存受控以及区块、维度卸载时的生命周期安全。

## 分支说明

| 分支 | 加载器 | Minecraft 版本 | Java 版本 |
|---|---|---|---|
| `neo/1.21.1` | NeoForge | `1.21.1` | 21 |
| `forge/1.20.1` | Forge | `1.20.1` | 17 |

## 核心改动与 1.20.1 移植亮点

- **跨维度隔离与边界路由修复**：按维度隔离运行时光照管理器，修复跨区块边界的更新路由与批量写入边界追踪；在光照线程提交结果前核对目标 `LightChunk` 实例身份，防止过期任务覆盖新区块。
- **区段级轻量化快照（Section Snapshots）**：在服务端主线程仅捕获 `PalettedContainer` 区段快照并借助 `maybeHas` 对均匀区段走快速路径；静态方块材质在区段内按身份缓存复用，仅对依赖方框形状的方块（`useShapeForLightOcclusion`）按格采样，将数组解包与填充移至后台工作线程。
- **发布前启用原版光源**：在 `ThreadedLevelLightEngineMixin` 提交计算结果前确保调用 `setLightEnabled(chunkPos, true)`，修复接管 `lightChunk` 后天空光缓冲段及回退更新出现全黑的问题。
- **有界内存预算、空闲驱逐与数组池化**：
  - 通过 `JobAdmission` 限制在途后台任务数量。
  - 区域缓存新增字节预算上限（`cacheBudgetMB`，默认 `32` MiB）与空闲超时驱逐（`regionIdleTimeoutSeconds`，默认 `20` 秒）。
  - 使用引用计数保护计算与发布阶段中的区域数组所有权。
  - 引入 `RegionLightDataPool` 与淘汰数组交接复用机制，减少大数组重复分配与 GC 压力。
- **区块与维度卸载引用清理**：
  - 将区域缓存中的区块身份校验改为 `WeakReference` + `refersTo`，避免缓存强引用保活已卸载区块。
  - 监听服务端 `ChunkEvent.Unload` 与 `LevelEvent.Unload`：卸载区块时使核心及 halo 覆盖区域失效、递增 epoch、清理过期提交并回收空闲数组；维度卸载时关闭并移除对应管理器。
- **世界生成静态行材质复用**：`WorldgenMaterialRows` 在世界生成提取阶段对均匀区段整段填充，对非均匀区段按 16 格静态行进行身份校验并复用已解析材质。
- **天空光前沿播种优化**：记录每列光照截断高度，仅向传播队列注入有效边界（frontier）种子，跳过无意义的内部满光传播并优化运行时区域路由。
- **Forge 1.20.1 专属适配**：
  - 在 `lightChunk` 完成回调中通过 `ChunkMapAccessor#lumen$releaseLightTicket` 释放原版光照票据，防止区块加载阻塞。
  - 补充 `pack.mcmeta`（`pack_format: 15`）及 Forge 47.x 所需的 Mixin SRG refmap 映射（`lumen.refmap.json`）。
  - 移除仅适用于 1.21.1 的 Sable 兼容 Mixin，完整保留所有核心光照引擎优化与单元测试。

## 服务端配置

配置文件：`lumen-server.toml`。

| 配置项 | 默认值 | 取值范围 | 说明 |
|---|---:|---|---|
| `enabled` | `true` | `true` / `false` | Lumen 总开关 |
| `regionChunks` | `1` | `1..16` | 单个区域的核心区块边长 |
| `haloChunks` | `0` | `0..2` | 区域四周的额外 halo 区块缓冲 |
| `maxBatchChunks` | `64` | `1..512` | 单次运行时批处理最大区块数 |
| `maxCachedRegions` | `128` | `1..4096` | 单维度最大缓存区域数 |
| `cacheBudgetMB` | `32` | `1..4096` | 运行时光照区域缓存最大内存预算（MiB） |
| `regionIdleTimeoutSeconds` | `20` | `0..3600` | 空闲缓存区域驱逐超时秒数（`0` 为禁用） |
| `enableWorldgen` | `true` | `true` / `false` | 是否接管世界生成阶段 `lightChunk` |
| `enableRuntime` | `true` | `true` / `false` | 是否接管运行时方块/天空光更新 |
| `enableSky` | `true` | `true` / `false` | 是否启用天空光计算 |
| `enableBlock` | `true` | `true` / `false` | 是否启用方块光计算 |
| `verboseLogging` | `false` | `true` / `false` | 是否输出详细日志 |
| `debug` | `false` | `true` / `false` | 是否启用调试/基准统计采集 |

所有配置均可通过 `lumen.*` 前缀的 JVM 系统属性覆盖（例如 `-Dlumen.debug=true`）。

## 模组兼容性

- **Starlight** / **ScalableLux**（及其他替换原版光照引擎的模组）：不兼容，请勿同时安装。

## 构建与测试

需要 **Java 17**（Gradle 8.8 + ForgeGradle 6）：

```bash
./gradlew test build
```

包含 12 个单元测试类（共 50 个测试用例），覆盖方块/天空光传播、区段快照、世界生成行材质复用、缓存预算与空闲驱逐、区块卸载清理、任务准入控制及原版天空光存储发布行为。

构建产物位于 `build/libs/lumen-forge-1.20.1-1.0.0.jar`。

## 许可证与致谢

- 本项目采用 [Mozilla Public License 2.0（MPL-2.0）](LICENSE) 许可证。
- 基于 **DenisMasterHerobrine** 的 **Lucis** 开发与改进。
