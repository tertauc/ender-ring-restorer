# Ender Ring Restorer

[English](README.md) | [简体中文](README.zh-CN.md) | **[繁體中文](README.zh-TW.md)**

在 Minecraft **26.4.1（Deep Freeze 熱修）** 上重現終界「星環 / 環形虛空」地形 bug（[MC-159283](https://bugs.mojang.com/browse/MC/issues/MC-159283)）的 Fabric mod。

- 目標版本：Minecraft 26.4.1
- 載入器：Fabric Loader 0.20.1+
- Java：25+
- 產物：`ender-ring-restorer/build/libs/ender-ring-restorer-0.1.0+mc26.4.1.jar`

---

## 1. 現象

自 1.14.4 / 19w36a 起，終界（The End）在距離原點約 **370,720 格**以外的地方開始出現**同心圓環狀的虛空帶**：一圈陸地、一圈虛空交替出現，環間距隨半徑增大而逐漸縮小。26.3 版本該 bug 被**意外修復**（修復方式見第 3 節），26.4.1 依舊保持修復狀態。本 mod 用**原本的程式錯誤**把它重新帶回來。

## 2. 成因

舊版 `EndIslandFunction.getHeightValue` 裡，主島密度是這樣算的（`x`、`z` 為區塊座標，即 `blockX / 8`）：

```java
float errorWithNaN = 100 - Mth.sqrt(x * x + z * z) * 8;   // ← 問題所在
errorWithNaN = Mth.clamp(errorWithNaN, -100, 80);
```

`x * x + z * z` 是 **32 位元 int 運算**。當 `x² + z² > 2³¹ - 1` 時發生**整數溢位**，回繞成負數：

```
s_actual = (x² + z²) - 2³²   →   負數
Mth.sqrt(負數) = NaN
```

NaN 順著 `sloped_cheese → lerp → squeeze → final_density` 一路傳播，整根密度柱變成 NaN，判定為空氣 → **虛空**。

### 為什麼是「同心圓環」而不是一整塊虛空

溢位以 `2³²` 為週期。記 `s = x² + z²`，則：

- `s mod 2³² ∈ [0, 2³¹)` → 有號 int 為正 → **陸地**
- `s mod 2³² ∈ [2³¹, 2³²)` → 有號 int 為負 → **虛空**

由於 `s` 只與到原點的距離有關，每一段區間都對應一個**圓環帶**，因此形成同心圓環。第 k 個虛空環的半徑範圍（換算成方塊，乘以 8）：

```
r_start(k) = 8 · √(k·2³² + 2³¹)
r_end(k)   = 8 · √((k+1)·2³²)
```

關鍵數值（已在 `RingVerify2` 中逐一核對）：

| k | 虛空環起點（格） | 虛空環終點（格） |
|---|-----------------|-----------------|
| 0 | 370,727.6 | 524,288 |
| 1 | 642,119.0 | 741,455.2 |
| 2 | 828,972.1 | 908,093.5 |
| 3 | 980,853.0 | 1,048,576 |

每個環的理論面積恆為 `π · 2³⁷ ≈ 4.32 × 10¹¹ 方塊²`，環間距 `ΔR_k ≈ 524,288 / √k`（因此越往外環越密，但收斂極慢，在 30,000,000 的世界邊界內看不到收斂點）。

## 3. 26.3 為什麼被「意外修復」

26.3 把主島密度從 Java 程式碼搬到了**資料驅動的密度函數**。`end/islands.json` 現在是：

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

主島項改由 `distance_to_point` 計算。它在內部用 **float**（`Mth.length`）而非 int，`sqrt` 永遠不會溢位，於是環形虛空消失。原本的 `EndIslandFunction` 被改名為 `end_outer_islands`，只負責外圍小島。

> 數學上二者等價：`√((x/8)²+(z/8)²)·8 = √(x²+z²)`，所以修復版與非溢位區間的舊版結果一致——**唯一的差別就是不再溢位**。

## 4. 為什麼做 Mod 而不是資料包

| 方案 | 能否重現 | 原因 |
|------|---------|------|
| **資料包** | ✗ | 資料包密度函數只有 float/double 運算，**無法表達 int 溢位**。用 `distance_to_point` + 取模去硬湊環帶只是「模擬外觀」，不是「原本的程式錯誤」，違背需求。 |
| **Fabric Mod** | ✓ | 可以直接在 `distance_to_point` 的取樣點裡重新執行那句 int 表示式，**精確還原** NaN 的產生條件。 |

因此選擇 Fabric mod，注入點選在**主島項**（`distance_to_point`）而非外圍小島。

## 5. 工作原理（Mixin 細節）

兩個 Mixin 協同運作：第一個還原原本的 int 溢位，第二個讓環帶在替換終界地形的資料包下依然生效。

### 5.1 `DistanceToPointFunctionSamplerMixin` —— 還原原本的錯誤

注入
`net.minecraft.world.level.levelgen.densityfunction.generator.DistanceToPointFunction$Sampler#sampleValue`：

```java
if (metric != EUCLIDEAN || x != 0 || y != 0 || z != 0) return;  // 僅命中 end/islands 的主島項
if (EndRing.isVoid(blockX, blockZ)) {                          // 還原 int 溢位
    cir.setReturnValue(Float.NaN);
}
```

`EndRing.isVoid` 是共用的環帶判定：

```java
int sectionX = blockX / 8;
int sectionZ = blockZ / 8;
return sectionX * sectionX + sectionZ * sectionZ < 0;
```

不溢位時原樣返回 26.4.1 的真實距離，因此**非環帶區域與 26.4.1 原版表現完全一致**。

#### 為什麼注入主島項，而不是 `end_outer_islands`？

26.3+ 的結構是 `max(主島項, end_outer_islands)`，而 `MaxSampler` 的兩條取樣路徑對 NaN 的處理不同：

- **純量路徑** `sampleValue`：用 `Math.max`，NaN 會傳播；
- **批次路徑** `sampleVolume`（世界生成實際走的路徑，配合 `interpolated` 使用）：先把**左側**寫入輸出緩衝，再用 `if (right > left)` 決定是否覆蓋。`NaN` 參與比較恆為 `false`，所以：

  - 左側（主島項）是 NaN → 緩衝保持 NaN → **虛空成立** ✅
  - 右側（外圍小島）是 NaN → 不覆蓋，NaN 被丟棄 ❌

所以必須讓**主島項**（`max` 的左側）變 NaN。若注入 `end_outer_islands`，NaN 會在批次路徑裡被吃掉，環帶根本不會出現。

NaN 之後會依次穿過 `sub / clamp / slice / mul / max / add / lerp / blend_density / squeeze` 等運算子，這些運算子全部保持 NaN（已逐類核對 26.4.1 反編譯位元碼），最終 `final_density = NaN`，判定為空氣。

### 5.2 `RandomStateMixin` —— 讓環帶免疫資料包

5.1 只在**原版** `minecraft:end/islands` 真正被求值時才生效。像 **Nullscape** 這類地形資料包會整套替換終界的 noise router，原版函數根本不會被取樣，5.1 直接靜默——環帶消失。

修法是掛在「所有密度函數編譯的唯一漏斗」上，無論資料包描述出什麼樣的 router 都繞不開：

```
NoiseBasedChunkGenerator.doFill
  → noiseChunk.cachingSamplers()                     // = RandomState.samplersWithContext(context)
      .get(settings.value().noiseRouter().finalDensity())
  → RandomState$2.get(function)                      // 匿名 DensitySamplerSet
  → RandomState.getSampler(function)                 // ← 唯一漏斗，也是注入點
  → DensityFunctionCompiler.getSampler(function)
```

`RandomStateMixin` 注入 `RandomState#getSampler` 的 **RETURN**，當被請求的函數正是 router 的 `finalDensity` 時，換成一個快取好的 `RingVoidSampler`，把編譯產物包一層：

```java
if (function != this.router.finalDensity()) return;
cir.setReturnValue(this.enderRingRestorer$ringSampler);
```

`RingVoidSampler` 先代理真實取樣，再把所有環帶儲存格覆寫成 `NaN`：

```java
@Override
public void sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume) {
    this.delegate.sampleVolume(context, buffer, volume);
    // 對每個 (blockX, blockZ) 落在環帶內的儲存格：buffer.set(index, Float.NaN)
}
```

兩個入口都涵蓋：`sampleVolume` 負責批次填充，`sampleValue` 負責純量查詢（高度圖、基礎柱、`NoiseSpawnFinder`）。預設 `bind` 產出的 `DensitySampler.Bound` 會原樣回呼這兩個方法，所以包裝器一定在鏈路上。

**為什麼恆等判斷是安全的。** `doFill` 取的是 `settings.value().noiseRouter().finalDensity()`，而 Mixin 比對的是 `RandomState.router.finalDensity()`。兩者是同一個物件：`ChunkMap` 用 `RandomState.create(noiseRegistry, seed, noiseBasedChunkGenerator.generatorSettings().value())` 建狀態，`RandomState.create` 又原樣保存 `settings.noiseRouter()`。資料包可以把整個 router 換掉，但只要兩側讀的是同一個 `NoiseGeneratorSettings` 實例，判斷就成立。

### 5.3 為什麼 `NaN` 最終變成空氣

`doFill` 自己並不比較密度，而是交給含水層：

```java
BlockState state = aquifer.computeSubstance(blockX, blockY, blockZ, (double) density);
if (state == null) state = settings.value().defaultBlock();   // 終界石
```

終界沒有含水層設定，走的是 `Aquifer.createDisabled`，其 `computeSubstance` 為：

```java
if (density > 0.0) return null;                    // 實心 → 預設方塊
return fluidPicker.computeFluid(x, y, z).at(y);    // 終界流體拾取器返回空氣
```

`NaN > 0.0` 為 `false`，於是落到流體拾取器，返回**空氣**——正是原本溢位所產生的結果。（已核對 26.4.1 位元碼：`dcmpl` 把 NaN 當作 `-1`，因此走 `ifle` 分支；基於雜訊的含水層行為一致。）

## 6. 安裝

1. 安裝 **Fabric Loader 0.20.1+**（Minecraft 26.4.1）與 **Java 25**。
2. 把 `ender-ring-restorer-0.1.0+mc26.4.1.jar` 放進 `.minecraft/mods/`。
3. 啟動遊戲。日誌出現 `Ender Ring Restorer loaded ...` 即成功。

## 7. 使用與驗證

環帶只影響**新生成**的區塊，對已生成的區塊無效。進入終界後飛到遠處觀察：

```
# 切旁觀/創造，直接傳送到環帶附近
/execute in minecraft:the_end run tp @s 400000 80 0     # 應落在虛空環帶內
/execute in minecraft:the_end run tp @s 524288 80 0     # 陸地恢復
/execute in minecraft:the_end run tp @s 741455 80 0     # 第二個虛空環帶
```

對照表：

| 半徑區間（格） | 表現 |
|---------------|------|
| 0 – 370,727 | 正常地形 |
| **370,728 – 524,287** | **虛空（環帶 0）** |
| 524,288 – 741,454 | 陸地 |
| **741,455 – 908,093** | **虛空（環帶 1）** |
| … | 依此類推，環帶逐漸變窄 |

## 8. 從原始碼建置

專案位於 `ender-ring-restorer/`：

```
./gradlew build
```

開箱即用，受限網路下也可直接建置：

- `settings.gradle` 把 Mojang 的資源與函式庫 CDN（`resources.download.minecraft.net`、`libraries.minecraft.net`）重定向到 BMCLAPI 映像站，在官方位址被封鎖時仍可存取。
- `build.gradle` 把該映像站限制為僅提供 Mojang 自家產物（`com.mojang`，以及 `org.lwjgl`、`at.yawk.lz4`、`net.java.dev.jna` 的 `-mojang` 版本），其餘第三方 Minecraft 函式庫全部走 Maven Central（並以阿里雲映像站作為回退）。這是必要的：該映像站在批次下載 jar 時不穩定，而 Loom 又把它排在 Maven Central 之前。

若要強制使用官方 Mojang CDN，可加 `-PuseOfficialCdn`：

```
./gradlew build -PuseOfficialCdn
```

26.3+ 不再發布混淆 jar，因此**不需要對應與 refmap**，Mixin 直接用字面名比對即可。建置已在 JDK 25 上用 `./gradlew build` 驗證通過。

### 26.4.1 移植說明

26.4.1 專案沿用 Fabric 為 26.4 系列推薦的工具鏈（[26.4 公告](https://fabricmc.net/2026/12/08/264.html)）：**Loom 1.19.7**、**Gradle 9.8.0**、**Fabric Loader 0.20.1**。26.4.1 是針對圖形裝置崩潰、Realms 上傳與世界重置、洞穴內下雨、舊區塊敵對生物生成以及藥水效果後 FOV 上限的熱修；它沒有改動任何世界生成或密度函數程式碼，26.4 自身的 mod 側變更（渲染、流體、用戶端註冊表、指令、方塊音效、發射器行為）同樣不在該管線內：

- `DistanceToPointFunction$Sampler` 的 `x / y / z / metric` 欄位與 `sampleValue` 仍在，
- `RandomState#getSampler` 仍回傳編譯後的 `DensitySampler`，
- `DensitySampler` / `DensityBuffer` / `DensityVolume` / `SamplerContext` 的簽章保持不變。

因此兩個注入點原樣沿用，只變動了版本常數。上述結論均用 `javap` 針對 26.4.1 的 jar 重新核對，而非憑假設。

#### 26.4 系列的 Mojang 定製包與倉庫規則

26.4 引入了 Mojang 定製的 `-mojang` 版本 LWJGL（`3.4.3-mojang`）、lz4-java 與 JNA，26.4.1 繼續使用它們。這些產物只發布在 Mojang 的函式庫倉庫，Maven Central 上並不存在，因此 `build.gradle` 在（鏡像後的）Mojang 倉庫上放行了 `org.lwjgl`、`at.yawk.lz4` 和 `net.java.dev.jna`。其餘第三方函式庫仍全部走 Maven Central，保留了當初限制該倉庫的初衷。

### 目錄結構

```
src/main/java/dev/enderring/restorer/
├── EnderRingRestorer.java                        # ModInitializer，僅列印載入日誌
├── EndRing.java                                  # 共用環帶判定（int 溢位）
├── RingVoidSampler.java                          # 包裝 final_density，把環帶強制為 NaN
└── mixin/
    ├── DistanceToPointFunctionSamplerMixin.java  # 在原版 end/islands 上還原 int 溢位
    └── RandomStateMixin.java                     # 在 RandomState#getSampler 處免疫資料包
src/main/resources/
├── fabric.mod.json
├── ender-ring-restorer.mixins.json
└── assets/ender-ring-restorer/icon.png
```

## 9. 相容性與注意事項

- 第一層只影響 `end/islands.json` 中「原點 + 歐幾里得」的 `distance_to_point`（26.3+ 原版只有這一處使用）；第二層直接作用於終界最終的 `final_density`。兩者都只在終界維度生效。
- **相容改寫終界地形的資料包**（如 Nullscape）：環帶在 `RandomState#getSampler` 處切開，無論資料包把 noise router 換成什麼，環帶照常出現。但資料包後續追加的地表規則 / 地物不在本 mod 影響範圍內。
- 需要 Java 25；低於 26.3 的版本本身就是壞的，無需本 mod。
- 與其他修改終界地形生成的 mod 可能衝突（取決於其注入點是否與本 mod 重合）。
- 屬於「還原 bug」性質，會顯著改變遠距離終界地形，請勿用於正常存檔。

## 10. 參考

- [終界星環地形成因（知乎）](https://zhuanlan.zhihu.com/p/1933391363480752876)
- [MC-159283](https://bugs.mojang.com/browse/MC/issues/MC-159283)
- [End Void Rings – MCDF Wiki](https://mcdf.wiki.gg/wiki/Java_Edition:End_Void_Rings)
- [Fabric for Minecraft 26.4](https://fabricmc.net/2026/12/08/264.html)
- [Minecraft: Java Edition 26.4](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4)
- [Minecraft: Java Edition 26.4.1](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4-1)
