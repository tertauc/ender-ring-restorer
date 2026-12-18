# Ender Ring Restorer

**[English](README.md)** | [简体中文](README.zh-CN.md) | [繁體中文](README.zh-TW.md)

A Fabric mod that restores The End's "ring / circular void" terrain bug ([MC-159283](https://bugs.mojang.com/browse/MC/issues/MC-159283)) on Minecraft **26.4.1 (Deep Freeze hotfix)**.

- Target: Minecraft 26.4.1
- Loader: Fabric Loader 0.20.1+
- Java: 25+
- Artifact: `ender-ring-restorer/build/libs/ender-ring-restorer-0.1.0+mc26.4.1.jar`

---

## 1. Symptom

Since 1.14.4 / 19w36a, The End has shown **concentric circular void bands** beyond roughly **370,720 blocks** from the origin: alternating rings of land and void, with the gap between rings shrinking as the radius grows. In 26.3 this bug was **accidentally fixed** (see section 3), and it is still fixed in 26.4.1. This mod brings it back using the **original code error**.

## 2. Cause

In the old `EndIslandFunction.getHeightValue`, the main island density was computed like this (`x`, `z` are chunk coordinates, i.e. `blockX / 8`):

```java
float errorWithNaN = 100 - Mth.sqrt(x * x + z * z) * 8;   // ← the problem
errorWithNaN = Mth.clamp(errorWithNaN, -100, 80);
```

`x * x + z * z` is **32-bit int arithmetic**. When `x² + z² > 2³¹ - 1`, it **overflows** and wraps to a negative value:

```
s_actual = (x² + z²) - 2³²   →   negative
Mth.sqrt(negative) = NaN
```

NaN propagates through `sloped_cheese → lerp → squeeze → final_density`, turning the whole density column into NaN, which is classified as air → **void**.

### Why rings instead of one big void

The overflow has a period of `2³²`. Let `s = x² + z²`:

- `s mod 2³² ∈ [0, 2³¹)` → signed int is positive → **land**
- `s mod 2³² ∈ [2³¹, 2³²)` → signed int is negative → **void**

Because `s` depends only on the distance from the origin, each interval corresponds to a **ring band**, producing concentric rings. The radius range of the k-th void ring (in blocks, multiplied by 8):

```
r_start(k) = 8 · √(k·2³² + 2³¹)
r_end(k)   = 8 · √((k+1)·2³²)
```

Key values (verified one by one in `RingVerify2`):

| k | Void ring start (blocks) | Void ring end (blocks) |
|---|--------------------------|------------------------|
| 0 | 370,727.6 | 524,288 |
| 1 | 642,119.0 | 741,455.2 |
| 2 | 828,972.1 | 908,093.5 |
| 3 | 980,853.0 | 1,048,576 |

Each ring's theoretical area is exactly `π · 2³⁷ ≈ 4.32 × 10¹¹ blocks²`, and the ring spacing is `ΔR_k ≈ 524,288 / √k` (so rings get denser outward, but converge very slowly — no convergence point is visible within the 30,000,000 world border).

## 3. Why 26.3 "accidentally fixed" it

26.3 moved the main island density out of Java code and into a **data-driven density function**. `end/islands.json` is now:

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

The main island term is now computed by `distance_to_point`. Internally it uses **float** (`Mth.length`) rather than int, so `sqrt` can never overflow and the ring void disappears. The original `EndIslandFunction` was renamed to `end_outer_islands` and now only handles the outer small islands.

> Mathematically the two are equivalent: `√((x/8)²+(z/8)²)·8 = √(x²+z²)`, so the fixed version matches the old version outside the overflow range — **the only difference is that it no longer overflows**.

## 4. Why a mod instead of a data pack

| Approach | Reproduces? | Reason |
|----------|-------------|--------|
| **Data pack** | ✗ | Data-pack density functions only have float/double arithmetic and **cannot express int overflow**. Faking rings with `distance_to_point` + modulo only "simulates the appearance", not "the original code error", which defeats the purpose. |
| **Fabric mod** | ✓ | It can re-execute that int expression directly inside `distance_to_point`'s sampler, **precisely reproducing** the NaN condition. |

So a Fabric mod was chosen, injecting into the **main island term** (`distance_to_point`) rather than the outer islands.

## 5. How it works (Mixin details)

Two mixins cooperate. The first reproduces the original int overflow; the second makes the rings survive data packs that replace the End's terrain.

### 5.1 `DistanceToPointFunctionSamplerMixin` — reproduce the original error

Injects into
`net.minecraft.world.level.levelgen.densityfunction.generator.DistanceToPointFunction$Sampler#sampleValue`:

```java
if (metric != EUCLIDEAN || x != 0 || y != 0 || z != 0) return;  // only the main island term in end/islands
if (EndRing.isVoid(blockX, blockZ)) {                          // reproduce the int overflow
    cir.setReturnValue(Float.NaN);
}
```

`EndRing.isVoid` is the shared ring test:

```java
int sectionX = blockX / 8;
int sectionZ = blockZ / 8;
return sectionX * sectionX + sectionZ * sectionZ < 0;
```

When there is no overflow it returns 26.4.1's real distance unchanged, so **non-ring regions behave exactly like vanilla 26.4.1**.

#### Why inject the main island term instead of `end_outer_islands`?

26.3+ structure is `max(main island term, end_outer_islands)`, and `MaxSampler`'s two sampling paths handle NaN differently:

- **Scalar path** `sampleValue`: uses `Math.max`, so NaN propagates;
- **Bulk path** `sampleVolume` (the path world generation actually uses, together with `interpolated`): it writes the **left** side into the output buffer first, then uses `if (right > left)` to decide whether to overwrite. A `NaN` comparison is always `false`, so:

  - left (main island term) is NaN → the buffer stays NaN → **void holds** ✅
  - right (outer islands) is NaN → not overwritten, the NaN is discarded ❌

So the **main island term** (the left side of `max`) must become NaN. If you injected `end_outer_islands`, the NaN would be swallowed by the bulk path and no ring would appear.

After that, NaN passes through `sub / clamp / slice / mul / max / add / lerp / blend_density / squeeze`, all of which preserve NaN (each verified against 26.4.1 decompiled bytecode), ending in `final_density = NaN`, classified as air.

### 5.2 `RandomStateMixin` — make the rings data-pack-proof

5.1 only fires when the **vanilla** `minecraft:end/islands` function is actually evaluated. A terrain data pack such as **Nullscape** ships its own noise router, so the vanilla function is never sampled and 5.1 goes silent — the rings vanish.

The fix hooks the one place every density function is compiled through, no matter what router the loaded data packs describe:

```
NoiseBasedChunkGenerator.doFill
  → noiseChunk.cachingSamplers()                     // = RandomState.samplersWithContext(context)
      .get(settings.value().noiseRouter().finalDensity())
  → RandomState$2.get(function)                      // anonymous DensitySamplerSet
  → RandomState.getSampler(function)                 // ← the single funnel, and where we inject
  → DensityFunctionCompiler.getSampler(function)
```

`RandomStateMixin` injects at the **return** of `RandomState#getSampler` and, when the requested function is the router's `finalDensity`, hands back a cached `RingVoidSampler` wrapping the compiled sampler:

```java
if (function != this.router.finalDensity()) return;
cir.setReturnValue(this.enderRingRestorer$ringSampler);
```

`RingVoidSampler` delegates the real sampling, then overwrites every ring cell with `NaN`:

```java
@Override
public void sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume) {
    this.delegate.sampleVolume(context, buffer, volume);
    // for each cell whose (blockX, blockZ) lies in a ring band: buffer.set(index, Float.NaN)
}
```

Both entry points are covered: `sampleVolume` for the bulk fill and `sampleValue` for scalar queries (heightmaps, base columns, `NoiseSpawnFinder`). `DensitySampler.Bound` — produced by the default `bind` — delegates straight back into these two methods, so the wrapper is always on the path.

**Why the identity check is safe.** `doFill` asks for `settings.value().noiseRouter().finalDensity()`, while the mixin compares against `RandomState.router.finalDensity()`. Those are the same object: `ChunkMap` builds the state with `RandomState.create(noiseRegistry, seed, noiseBasedChunkGenerator.generatorSettings().value())`, and `RandomState.create` stores `settings.noiseRouter()` verbatim. A data pack can swap the whole router, but the comparison still holds because both sides read the same `NoiseGeneratorSettings` instance.

### 5.3 Why `NaN` ends up as air

`doFill` never compares the density itself; it hands it to the aquifer:

```java
BlockState state = aquifer.computeSubstance(blockX, blockY, blockZ, (double) density);
if (state == null) state = settings.value().defaultBlock();   // end stone
```

The End has no aquifer config, so `Aquifer.createDisabled` is used, whose `computeSubstance` is:

```java
if (density > 0.0) return null;                    // solid → default block
return fluidPicker.computeFluid(x, y, z).at(y);    // the End's fluid picker returns air
```

`NaN > 0.0` is `false`, so the call falls through to the fluid picker and yields **air** — exactly what the original overflow produced. (Verified against 26.4.1 bytecode: `dcmpl` maps NaN to `-1`, so the `ifle` branch is taken. The noise-based aquifer behaves identically.)

## 6. Installation

1. Install **Fabric Loader 0.20.1+** (Minecraft 26.4.1) and **Java 25**.
2. Put `ender-ring-restorer-0.1.0+mc26.4.1.jar` into `.minecraft/mods/`.
3. Launch the game. Success is indicated by `Ender Ring Restorer loaded ...` in the log.

## 7. Usage & verification

The rings only affect **newly generated** chunks, not already-generated ones. Fly far out in the End and observe:

```
# switch to spectator/creative, then teleport near the rings
/execute in minecraft:the_end run tp @s 400000 80 0     # should land inside a void ring
/execute in minecraft:the_end run tp @s 524288 80 0     # land restored
/execute in minecraft:the_end run tp @s 741455 80 0     # second void ring
```

Reference table:

| Radius range (blocks) | Appearance |
|-----------------------|------------|
| 0 – 370,727 | Normal terrain |
| **370,728 – 524,287** | **Void (ring 0)** |
| 524,288 – 741,454 | Land |
| **741,455 – 908,093** | **Void (ring 1)** |
| … | And so on; rings gradually narrow |

## 8. Building from source

The project lives in `ender-ring-restorer/`:

```
./gradlew build
```

The build works out of the box, including on restricted networks:

- `settings.gradle` redirects Mojang's asset and library CDNs (`resources.download.minecraft.net`, `libraries.minecraft.net`) to the BMCLAPI mirror, which stays reachable where the official hosts are blocked.
- `build.gradle` restricts that mirror to Mojang's own artifacts (`com.mojang`, plus the `-mojang` builds of `org.lwjgl`, `at.yawk.lz4` and `net.java.dev.jna`) and resolves every other third-party Minecraft library from Maven Central (with the Aliyun mirror as a fallback). This is required because the mirror is unreliable for bulk jar downloads and Loom places it ahead of Maven Central.

To force the official Mojang CDNs instead, add `-PuseOfficialCdn`:

```
./gradlew build -PuseOfficialCdn
```

26.3+ no longer ships obfuscated jars, so **no mappings or refmap are needed**; Mixin matches by literal names. The build was verified with `./gradlew build` on JDK 25.

### 26.4.1 port notes

The 26.4.1 project uses the toolchain Fabric recommends for the 26.4 line ([26.4 announcement](https://fabricmc.net/2026/12/08/264.html)): **Loom 1.19.7**, **Gradle 9.8.0** and **Fabric Loader 0.20.1**. 26.4.1 is a hotfix for graphics-device crashes, Realms uploads and world resets, rain inside caves, hostile-mob spawning in older chunks and the post-effect FOV cap. It changes no world-generation or density-function code, and 26.4's own modder-facing changes (rendering, fluids, client registries, commands, block sounds, dispense behaviours) were outside this pipeline as well:

- `DistanceToPointFunction$Sampler` still has the `x / y / z / metric` fields and `sampleValue`,
- `RandomState#getSampler` still returns the compiled `DensitySampler`,
- `DensitySampler` / `DensityBuffer` / `DensityVolume` / `SamplerContext` kept their signatures.

Both injection points therefore carry over unchanged; only the version constants moved. All of the above was re-verified against the 26.4.1 jar with `javap` rather than assumed.

#### Repository rule for the 26.4 line's Mojang builds

26.4 introduced Mojang-specific `-mojang` builds of LWJGL (`3.4.3-mojang`), lz4-java and JNA, and 26.4.1 uses them too. Those artifacts exist only on Mojang's library repository and are absent from Maven Central, so `build.gradle` whitelists `org.lwjgl`, `at.yawk.lz4` and `net.java.dev.jna` on the (mirrored) Mojang repository. Every other third-party library still resolves from Maven Central, which preserves the reason the repository was restricted in the first place.

### Directory structure

```
src/main/java/dev/enderring/restorer/
├── EnderRingRestorer.java                           # ModInitializer, only prints a load log
├── EndRing.java                                     # shared ring test (int overflow)
├── RingVoidSampler.java                             # wraps final_density, forces ring bands to NaN
└── mixin/
    ├── DistanceToPointFunctionSamplerMixin.java     # reproduce int overflow on vanilla end/islands
    └── RandomStateMixin.java                        # data-pack-proof carve at RandomState#getSampler
src/main/resources/
├── fabric.mod.json
├── ender-ring-restorer.mixins.json
└── assets/ender-ring-restorer/icon.png
```

## 9. Compatibility & notes

- Layer one only affects the `distance_to_point` with "origin + euclidean" in `end/islands.json` (26.3+ vanilla uses that function in exactly one place); layer two acts on the End's final `final_density`. Both apply only in the End dimension.
- **Compatible with data packs that rewrite End terrain** (e.g. Nullscape): the rings are carved at `RandomState#getSampler`, so they appear no matter what noise router a data pack installs. Surface rules or features a data pack adds afterwards are outside this mod's scope.
- Requires Java 25; versions below 26.3 are already broken, so this mod isn't needed there.
- May conflict with other mods that modify End terrain generation (depending on whether their injection points overlap this mod's).
- This is a "bug restoration": it significantly alters distant End terrain, so do not use it on normal saves.

## 10. References

- [Cause of the End ring terrain (Zhihu)](https://zhuanlan.zhihu.com/p/1933391363480752876)
- [MC-159283](https://bugs.mojang.com/browse/MC/issues/MC-159283)
- [End Void Rings – MCDF Wiki](https://mcdf.wiki.gg/wiki/Java_Edition:End_Void_Rings)
- [Fabric for Minecraft 26.4](https://fabricmc.net/2026/12/08/264.html)
- [Minecraft: Java Edition 26.4](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4)
- [Minecraft: Java Edition 26.4.1](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4-1)
