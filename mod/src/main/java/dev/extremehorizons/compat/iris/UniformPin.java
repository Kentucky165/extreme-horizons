package dev.extremehorizons.compat.iris;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;

/**
 * Iris keeps a pack's uniforms up to date only if a program it built reads them (CustomUniforms.optimise drops the
 * rest when the pipeline is made). Without Distant Horizons Iris builds no DH programs, so a uniform only the pack's
 * dh_* programs read was never set in ours - iterationT draws its LODs with "dhProjection": a zero matrix, every LOD
 * vertex at the origin, not one LOD pixel. The names the DH programs declare are pinned before that cut
 * (CustomUniformsPinMixin, PipelineUniformPinMixin).
 */
public interface UniformPin {
	void eh$pin(Set<String> names);

	Pattern UNIFORM = Pattern.compile("\\buniform\\s+\\w+\\s+([^;{}()]+);");
	Pattern NAME = Pattern.compile("^\\s*(\\w+)");

	/** every uniform name the sources declare */
	static void collect(ProgramSource source, Set<String> into) {
		if (source == null) {
			return;
		}
		for (var s : new java.util.Optional[] {source.getVertexSource(), source.getGeometrySource(), source.getTessControlSource(),
			source.getTessEvalSource(), source.getFragmentSource()}) {
			if (s.isEmpty()) {
				continue;
			}
			Matcher m = UNIFORM.matcher((String) s.get());
			while (m.find()) {
				for (String part : m.group(1).split(",")) {
					Matcher n = NAME.matcher(part);
					if (n.find()) {
						into.add(n.group(1));
					}
				}
			}
		}
	}
}
