# Ender Ring Restorer

[English](README.md) | **[简体中文](README.zh-CN.md)** | [繁體中文](README.zh-TW.md)

在 Minecraft **26.4.1（Deep Freeze 热修）** 上复现末地「星环 / 环形虚空」地形 bug（[MC-159283](https://bugs.mojang.com/browse/MC/issues/MC-159283)）的 Fabric mod。

- 目标版本：Minecraft 26.4.1
- 加载器：Fabric Loader 0.20.1+
- Java：25+
- 产物：`ender-ring-restorer/build/libs/ender-ring-restorer-0.1.0+mc26.4.1.jar`

---

## 1. 现象

自 1.14.4 / 19w36a 起，末地（The End）在距离原点约 **370,720 格**以外的地方开始出现**同心圆环状的虚空带**：一圈陆地、一圈虚空交替出现，环间距随半径增大而逐渐缩小。26.3 版本该 bug 被**意外修复**（修复方式见第 3 节），26.4.1 依旧保持修复状态。本 mod 用**原本的代码错误**把它重新带回来。

## 2. 成因

旧版 `EndIslandFunction.getHeightValue` 里，主岛密度是这样算的（`x`、`z` 为区块坐标，即 `blockX / 8`）：

```java
float errorWithNaN = 100 - Mth.sqrt(x * x + z * z) * 8;   // ← 问题所在
errorWithNaN = Mth.clamp(errorWithNaN, -100, 80);
```

`x * x + z * z` 是 **32 位 int 运算**。当 `x² + z² > 2³¹ - 1` 时发生**整数溢出**，回绕成负数：

```
s_actual = (x² + z²) - 2³²   →   负数
Mth.sqrt(负数) = NaN
```

NaN 顺着 `sloped_cheese → lerp → squeeze → final_density` 一路传播，整根密度柱变成 NaN，判定为空气 → **虚空**。

### 为什么是「同心圆环」而不是一整块虚空

溢出以 `2³²` 为周期。记 `s = x² + z²`，则：

- `s mod 2³² ∈ [0, 2³¹)` → 有符号 int 为正 → **陆地**
- `s mod 2³² ∈ [2³¹, 2³²)` → 有符号 int 为负 → **虚空**

由于 `s` 只与到原点的距离有关，每一段区间都对应一个**圆环带**，因此形成同心圆环。第 k 个虚空环的半径范围（换算成方块，乘以 8）：

```
r_start(k) = 8 · √(k·2³² + 2³¹)
r_end(k)   = 8 · √((k+1)·2³²)
```

关键数值（已在 `RingVerify2` 中逐一核对）：

| k | 虚空环起点（格） | 虚空环终点（格） |
|---|-----------------|-----------------|
| 0 | 370,727.6 | 524,288 |
| 1 | 642,119.0 | 741,455.2 |
| 2 | 828,972.1 | 908,093.5 |
| 3 | 980,853.0 | 1,048,576 |

每个环的理论面积恒为 `π · 2³⁷ ≈ 4.32 × 10¹¹ 方块²`，环间距 `ΔR_k ≈ 524,288 / √k`（因此越往外环越密，但收敛极慢，在 30,000,000 的世界边界内看不到收敛点）。

## 3. 26.3 为什么被「意外修复」

26.3 把主岛密度从 Java 代码搬到了**数据驱动的密度函数**。`end/islands.json` 现在是：

```json
{
  "type": "minecraft:max",
  "left": {
    "type": "minecraft:mul",
    "left": {
      "type": "minecraft:slice", "axis": "y", "coordinate": 0,
      "input": {
        "type": "minecraft:sub",
        "left": {
          "type": "minecraft:clamp",
          "input": {
            "type": "minecraft:sub",
            "left": 100.0,
            "right": { "type": "minecraft:distance_to_point", "metric": "euclidean", "point": [0,0,0] }
          },
          "min": -100.0, "max": 80.0
        },
        "right": 8.0
      }
    },
    "right": 0.0078125
  },
  "right": { "type": "minecraft:end_outer_islands" }
}
```

主岛项改由 `distance_to_point` 计算。它在内部用 **float**（`Mth.length`）而非 int，`sqrt` 永远不会溢出，于是环形虚空消失。原来的 `EndIslandFunction` 被改名为 `end_outer_islands`，只负责外围小岛。

> 数学上二者等价：`√((x/8)²+(z/8)²)·8 = √(x²+z²)`，所以修复版与非溢出区间的旧版结果一致——**唯一的区别就是不再溢出**。

## 4. 为什么做 Mod 而不是数据包

| 方案 | 能否复现 | 原因 |
|------|---------|------|
| **数据包** | ✗ | 数据包密度函数只有 float/double 运算，**无法表达 int 溢出**。用 `distance_to_point` + 取模去硬凑环带只是「模拟外观」，不是「原本的代码错误」，违背需求。 |
| **Fabric Mod** | ✓ | 可以直接在 `distance_to_point` 的采样点里重新执行那句 int 表达式，**精确还原** NaN 的产生条件。 |

因此选择 Fabric mod，注入点选在**主岛项**（`distance_to_point`）而非外围小岛。

## 5. 工作原理（Mixin 细节）

两个 Mixin 协同工作：第一个还原原本的 int 溢出，第二个让环带在替换末地地形的数据包下依然生效。

### 5.1 `DistanceToPointFunctionSamplerMixin` —— 还原原本的错误

注入
`net.minecraft.world.level.levelgen.densityfunction.generator.DistanceToPointFunction$Sampler#sampleValue`：

```java
if (metric != EUCLIDEAN || x != 0 || y != 0 || z != 0) return;  // 仅命中 end/islands 的主岛项
if (EndRing.isVoid(blockX, blockZ)) {                          // 还原 int 溢出
    cir.setReturnValue(Float.NaN);
}
```

`EndRing.isVoid` 是共用的环带判定：

```java
int sectionX = blockX / 8;
int sectionZ = blockZ / 8;
return sectionX * sectionX + sectionZ * sectionZ < 0;
```

不溢出时原样返回 26.4.1 的真实距离，因此**非环带区域与 26.4.1 原版表现完全一致**。

#### 为什么注入主岛项，而不是 `end_outer_islands`？

26.3+ 的结构是 `max(主岛项, end_outer_islands)`，而 `MaxSampler` 的两条采样路径对 NaN 的处理不同：

- **标量路径** `sampleValue`：用 `Math.max`，NaN 会传播；
- **批量路径** `sampleVolume`（世界生成实际走的路径，配合 `interpolated` 使用）：先把**左侧**写入输出缓冲，再用 `if (right > left)` 决定是否覆盖。`NaN` 参与比较恒为 `false`，所以：

  - 左侧（主岛项）是 NaN → 缓冲保持 NaN → **虚空成立** ✅
  - 右侧（外围小岛）是 NaN → 不覆盖，NaN 被丢弃 ❌

所以必须让**主岛项**（`max` 的左侧）变 NaN。若注入 `end_outer_islands`，NaN 会在批量路径里被吃掉，环带根本不会出现。

NaN 之后会依次穿过 `sub / clamp / slice / mul / max / add / lerp / blend_density / squeeze` 等算子，这些算子全部保持 NaN（已逐类核对 26.4.1 反编译字节码），最终 `final_density = NaN`，判定为空气。

### 5.2 `RandomStateMixin` —— 让环带免疫数据包

5.1 只在**原版** `minecraft:end/islands` 真正被求值时才生效。像 **Nullscape** 这类地形数据包会整套替换末地的 noise router，原版函数根本不会被采样，5.1 直接静默——环带消失。

修法是挂在「所有密度函数编译的唯一漏斗」上，无论数据包描述出什么样的 router 都绕不开：

```
NoiseBasedChunkGenerator.doFill
  → noiseChunk.cachingSamplers()                     // = RandomState.samplersWithContext(context)
      .get(settings.value().noiseRouter().finalDensity())
  → RandomState$2.get(function)                      // 匿名 DensitySamplerSet
  → RandomState.getSampler(function)                 // ← 唯一漏斗，也是注入点
  → DensityFunctionCompiler.getSampler(function)
```

`RandomStateMixin` 注入 `RandomState#getSampler` 的 **RETURN**，当被请求的函数正是 router 的 `finalDensity` 时，换成一个缓存好的 `RingVoidSampler`，把编译产物包一层：

```java
if (function != this.router.finalDensity()) return;
cir.setReturnValue(this.enderRingRestorer$ringSampler);
```

`RingVoidSampler` 先代理真实采样，再把所有环带单元格覆写成 `NaN`：

```java
@Override
public void sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume) {
    this.delegate.sampleVolume(context, buffer, volume);
    // 对每个 (blockX, blockZ) 落在环带内的单元格：buffer.set(index, Float.NaN)
}
```

两个入口都覆盖：`sampleVolume` 负责批量填充，`sampleValue` 负责标量查询（高度图、基础列、`NoiseSpawnFinder`）。默认 `bind` 产出的 `DensitySampler.Bound` 会原样回调这两个方法，所以包装器一定在链路上。

**为什么恒等判断是安全的。** `doFill` 取的是 `settings.value().noiseRouter().finalDensity()`，而 Mixin 比对的是 `RandomState.router.finalDensity()`。两者是同一个对象：`ChunkMap` 用 `RandomState.create(noiseRegistry, seed, noiseBasedChunkGenerator.generatorSettings().value())` 建状态，`RandomState.create` 又原样保存 `settings.noiseRouter()`。数据包可以把整个 router 换掉，但只要两侧读的是同一个 `NoiseGeneratorSettings` 实例，判断就成立。

### 5.3 为什么 `NaN` 最终变成空气

`doFill` 自己并不比较密度，而是交给含水层：

```java
BlockState state = aquifer.computeSubstance(blockX, blockY, blockZ, (double) density);
if (state == null) state = settings.value().defaultBlock();   // 末地石
```

末地没有含水层配置，走的是 `Aquifer.createDisabled`，其 `computeSubstance` 为：

```java
if (density > 0.0) return null;                    // 实心 → 默认方块
return fluidPicker.computeFluid(x, y, z).at(y);    // 末地流体拾取器返回空气
```

`NaN > 0.0` 为 `false`，于是落到流体拾取器，返回**空气**——正是原本溢出所产生的结果。（已核对 26.4.1 字节码：`dcmpl` 把 NaN 当作 `-1`，因此走 `ifle` 分支；基于噪声的含水层行为一致。）

## 6. 安装

1. 安装 **Fabric Loader 0.20.1+**（Minecraft 26.4.1）与 **Java 25**。
2. 把 `ender-ring-restorer-0.1.0+mc26.4.1.jar` 放进 `.minecraft/mods/`。
3. 启动游戏。日志出现 `Ender Ring Restorer loaded ...` 即成功。

## 7. 使用与验证

环带只影响**新生成**的区块，对已生成的区块无效。进入末地后飞到远处观察：

```
# 切旁观/创造，直接传送到环带附近
/execute in minecraft:the_end run tp @s 400000 80 0     # 应落在虚空环带内
/execute in minecraft:the_end run tp @s 524288 80 0     # 陆地恢复
/execute in minecraft:the_end run tp @s 741455 80 0     # 第二个虚空环带
```

对照表：

| 半径区间（格） | 表现 |
|---------------|------|
| 0 – 370,727 | 正常地形 |
| **370,728 – 524,287** | **虚空（环带 0）** |
| 524,288 – 741,454 | 陆地 |
| **741,455 – 908,093** | **虚空（环带 1）** |
| … | 依此类推，环带逐渐变窄 |

## 8. 从源码构建

工程位于 `ender-ring-restorer/`：

```
./gradlew build
```

开箱即用，受限网络下也可直接构建：

- `settings.gradle` 把 Mojang 的资源与库 CDN（`resources.download.minecraft.net`、`libraries.minecraft.net`）重定向到 BMCLAPI 镜像，在官方地址被阻断时仍可访问。
- `build.gradle` 把该镜像限制为仅提供 Mojang 自家产物（`com.mojang`，以及 `org.lwjgl`、`at.yawk.lz4`、`net.java.dev.jna` 的 `-mojang` 版本），其余第三方 Minecraft 库全部走 Maven Central（并以阿里云镜像作为回退）。这是必要的：该镜像在批量下载 jar 时不稳定，而 Loom 又把它排在 Maven Central 之前。

若要强制使用官方 Mojang CDN，可加 `-PuseOfficialCdn`：

```
./gradlew build -PuseOfficialCdn
```

26.3+ 不再发布混淆 jar，因此**不需要映射与 refmap**，Mixin 直接用字面名匹配即可。构建已在 JDK 25 上用 `./gradlew build` 验证通过。

### 26.4.1 移植说明

26.4.1 工程沿用 Fabric 为 26.4 系列推荐的工具链（[26.4 公告](https://fabricmc.net/2026/12/08/264.html)）：**Loom 1.19.7**、**Gradle 9.8.0**、**Fabric Loader 0.20.1**。26.4.1 是针对图形设备崩溃、Realms 上传与世界重置、洞穴内下雨、旧区块敌对生物生成以及药水效果后 FOV 上限的热修；它没有改动任何世界生成或密度函数代码，26.4 自身的 mod 侧改动（渲染、流体、客户端注册表、命令、方块音效、发射器行为）同样不在该管线内：

- `DistanceToPointFunction$Sampler` 的 `x / y / z / metric` 字段与 `sampleValue` 仍在，
- `RandomState#getSampler` 仍返回编译后的 `DensitySampler`，
- `DensitySampler` / `DensityBuffer` / `DensityVolume` / `SamplerContext` 的签名保持不变。

因此两个注入点原样沿用，只变动了版本常量。上述结论均用 `javap` 针对 26.4.1 的 jar 重新核对，而非凭假设。

#### 26.4 系列的 Mojang 定制包与仓库规则

26.4 引入了 Mojang 定制的 `-mojang` 版本 LWJGL（`3.4.3-mojang`）、lz4-java 与 JNA，26.4.1 继续使用它们。这些产物只发布在 Mojang 的库仓库，Maven Central 上并不存在，因此 `build.gradle` 在（镜像后的）Mojang 仓库上放行了 `org.lwjgl`、`at.yawk.lz4` 和 `net.java.dev.jna`。其余第三方库仍全部走 Maven Central，保留了当初限制该仓库的初衷。

### 目录结构

```
src/main/java/dev/enderring/restorer/
├── EnderRingRestorer.java                        # ModInitializer，仅打印加载日志
├── EndRing.java                                  # 共用环带判定（int 溢出）
├── RingVoidSampler.java                          # 包装 final_density，把环带强制为 NaN
└── mixin/
    ├── DistanceToPointFunctionSamplerMixin.java  # 在原版 end/islands 上还原 int 溢出
    └── RandomStateMixin.java                     # 在 RandomState#getSampler 处免疫数据包
src/main/resources/
├── fabric.mod.json
├── ender-ring-restorer.mixins.json
└── assets/ender-ring-restorer/icon.png
```

## 9. 兼容性与注意事项

- 第一层只影响 `end/islands.json` 中「原点 + 欧几里得」的 `distance_to_point`（26.3+ 原版只有这一处使用）；第二层直接作用于末地最终的 `final_density`。两者都只在末地维度生效。
- **兼容改写末地地形的数据包**（如 Nullscape）：环带在 `RandomState#getSampler` 处切开，无论数据包把 noise router 换成什么，环带照常出现。但数据包后续追加的地表规则 / 地物不在本 mod 影响范围内。
- 需要 Java 25；低于 26.3 的版本本身就是坏的，无需本 mod。
- 与其他修改末地地形生成的 mod 可能冲突（取决于其注入点是否与本 mod 重合）。
- 属于「还原 bug」性质，会显著改变远距离末地地形，请勿用于正常存档。

## 10. 参考

- [末地星环地形成因（知乎）](https://zhuanlan.zhihu.com/p/1933391363480752876)
- [MC-159283](https://bugs.mojang.com/browse/MC/issues/MC-159283)
- [End Void Rings – MCDF Wiki](https://mcdf.wiki.gg/wiki/Java_Edition:End_Void_Rings)
- [Fabric for Minecraft 26.4](https://fabricmc.net/2026/12/08/264.html)
- [Minecraft: Java Edition 26.4](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4)
- [Minecraft: Java Edition 26.4.1](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4-1)
