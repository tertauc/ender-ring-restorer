package dev.enderring.restorer.mixin;

import dev.enderring.restorer.RingVoidSampler;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Makes the void rings survive terrain-replacing datapacks.
 *
 * <p>{@code RandomState#getSampler} is the only place a density function is compiled into a
 * sampler, and every consumer goes through it: {@code NoiseBasedChunkGenerator#doFill} reaches
 * it via {@code NoiseChunk#cachingSamplers()}, while heightmap and base-column queries reach it
 * via {@code sampleBlockValueUncached}. A datapack can swap the whole noise router, but it
 * cannot opt out of this method, so the router's {@code finalDensity} is wrapped here and the
 * ring bands are forced to air for every generator that reads it.
 *
 * <p>The comparison is by identity because {@code NoiseBasedChunkGenerator} asks for exactly
 * the instance held by the router it was built from
 * ({@code settings.value().noiseRouter().finalDensity()}), and {@code RandomState} stores that
 * same router.
 */
@Mixin(RandomState.class)
public class RandomStateMixin {
	@Shadow
	@Final
	private NoiseRouter router;

	@Unique
	private DensitySampler enderRingRestorer$ringSampler;

	@Inject(method = "getSampler", at = @At("RETURN"), cancellable = true)
	private void enderRingRestorer$carveRings(DensityFunction function, CallbackInfoReturnable<DensitySampler> cir) {
		if (function != this.router.finalDensity()) {
			return;
		}

		// The compiler hands back one cached sampler per function, so a single wrapper is enough.
		DensitySampler wrapped = this.enderRingRestorer$ringSampler;

		if (wrapped == null) {
			wrapped = new RingVoidSampler(cir.getReturnValue());
			this.enderRingRestorer$ringSampler = wrapped;
		}

		cir.setReturnValue(wrapped);
	}
}
