package dev.enderring.restorer;

import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/**
 * Wraps the compiled final-density sampler and forces every ring band to {@code NaN}.
 *
 * <p>This is the datapack-proof half of the mod. {@code DistanceToPointFunctionSamplerMixin}
 * reproduces the original error, but it only fires when the terrain actually evaluates
 * {@code minecraft:end/islands}: a datapack such as Nullscape replaces the End's noise settings
 * with its own density graph, and the vanilla function is never sampled at all.
 *
 * <p>{@code RandomState#getSampler} is the single funnel every density function is compiled
 * through, whatever graph the loaded datapacks describe, so wrapping the router's
 * {@code finalDensity} there survives any datapack. {@code NoiseBasedChunkGenerator#doFill}
 * reads this sampler for the whole chunk column and treats a {@code NaN} density as air
 * ({@code Aquifer} only returns the default block for {@code density > 0}, and every comparison
 * against {@code NaN} is false), which is exactly what the original overflow produced.
 */
public final class RingVoidSampler implements DensitySampler {
	private final DensitySampler delegate;

	public RingVoidSampler(DensitySampler delegate) {
		this.delegate = delegate;
	}

	@Override
	public void sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume) {
		this.delegate.sampleVolume(context, buffer, volume);

		for (int z = 0; z < volume.sizeZ(); z++) {
			int blockZ = volume.blockZ(z);

			for (int x = 0; x < volume.sizeX(); x++) {
				if (!EndRing.isVoid(volume.blockX(x), blockZ)) {
					continue;
				}

				for (int y = 0; y < volume.sizeY(); y++) {
					buffer.set(volume.indexUnchecked(x, y, z), Float.NaN);
				}
			}
		}
	}

	@Override
	public float sampleValue(SamplerContext context, int blockX, int blockY, int blockZ) {
		if (EndRing.isVoid(blockX, blockZ)) {
			return Float.NaN;
		}

		return this.delegate.sampleValue(context, blockX, blockY, blockZ);
	}
}
