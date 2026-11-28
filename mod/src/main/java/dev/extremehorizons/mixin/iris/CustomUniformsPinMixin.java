package dev.extremehorizons.mixin.iris;

import dev.extremehorizons.compat.iris.UniformPin;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import net.irisshaders.iris.uniforms.custom.cached.CachedUniform;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** see {@link UniformPin}: the pinned uniforms count as read by a program (location -1: never pushed anywhere) */
@Mixin(value = CustomUniforms.class, remap = false)
public abstract class CustomUniformsPinMixin implements UniformPin {
	@Shadow
	@Final
	private List<CachedUniform> uniformOrder;
	@Shadow
	@Final
	private Map<Object, Object2IntMap<CachedUniform>> locationMap;
	@Unique
	private static final Object EH_PIN = new Object();

	@Override
	public void eh$pin(Set<String> names) {
		Object2IntMap<CachedUniform> pinned = new Object2IntOpenHashMap<>();
		for (CachedUniform u : uniformOrder) {
			if (names.contains(u.getName())) {
				pinned.put(u, -1);
			}
		}
		locationMap.put(EH_PIN, pinned);
	}
}
