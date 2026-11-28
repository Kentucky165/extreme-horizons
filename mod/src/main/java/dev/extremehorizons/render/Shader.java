package dev.extremehorizons.render;

import dev.extremehorizons.ExtremeHorizons;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL43;

/**
 * Our own GLSL programs (not blaze3d pipelines: they need SSBOs, compute and gl_BaseInstance). Sources live in
 * assets/extremehorizons/shaders; "#include name" pulls in another file, and {@code defines} are injected after the
 * #version line.
 */
public final class Shader {
	public final int id;
	private final String name;
	private final Map<String, Integer> uniforms = new HashMap<>();

	private Shader(int id, String name) {
		this.id = id;
		this.name = name;
	}

	public static Shader graphics(String name, String vs, String fs, String defines) {
		int v = compile(GL20.GL_VERTEX_SHADER, source(vs, defines), name + "/" + vs);
		int f = compile(GL20.GL_FRAGMENT_SHADER, source(fs, defines), name + "/" + fs);
		int p = GL20.glCreateProgram();
		GL20.glAttachShader(p, v);
		GL20.glAttachShader(p, f);
		link(p, name);
		GL20.glDeleteShader(v);
		GL20.glDeleteShader(f);
		return new Shader(p, name);
	}

	public static Shader compute(String name, String cs, String defines) {
		int c = compile(GL43.GL_COMPUTE_SHADER, source(cs, defines), name + "/" + cs);
		int p = GL20.glCreateProgram();
		GL20.glAttachShader(p, c);
		link(p, name);
		GL20.glDeleteShader(c);
		return new Shader(p, name);
	}

	public int uniform(String n) {
		return uniforms.computeIfAbsent(n, k -> GL20.glGetUniformLocation(id, k));
	}

	public void delete() {
		GL20.glDeleteProgram(id);
	}

	private static void link(int p, String name) {
		GL20.glLinkProgram(p);
		if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == 0) {
			String log = GL20.glGetProgramInfoLog(p, 32768);
			GL20.glDeleteProgram(p);
			throw new IllegalStateException("link failed for " + name + ":\n" + log);
		}
	}

	private static int compile(int type, String src, String name) {
		int s = GL20.glCreateShader(type);
		GL20.glShaderSource(s, src);
		GL20.glCompileShader(s);
		if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == 0) {
			String log = GL20.glGetShaderInfoLog(s, 32768);
			GL20.glDeleteShader(s);
			ExtremeHorizons.LOG.error("shader source {}:\n{}", name, numbered(src));
			throw new IllegalStateException("compile failed for " + name + ":\n" + log);
		}
		return s;
	}

	private static String numbered(String src) {
		StringBuilder b = new StringBuilder();
		String[] lines = src.split("\n");
		for (int i = 0; i < lines.length; i++) {
			b.append(i + 1).append(": ").append(lines[i]).append('\n');
		}
		return b.toString();
	}

	static String source(String file, String defines) {
		String src = read(file);
		StringBuilder out = new StringBuilder();
		boolean versionSeen = false;
		for (String line : src.split("\n")) {
			String t = line.trim();
			if (t.startsWith("#include ")) {
				out.append(read(t.substring(9).trim())).append('\n');
				continue;
			}
			out.append(line).append('\n');
			if (!versionSeen && t.startsWith("#version")) {
				versionSeen = true;
				if (defines != null && !defines.isEmpty()) {
					out.append(defines).append('\n');
				}
				if (GlCaps.drawParametersArb) {
					out.append("#extension GL_ARB_shader_draw_parameters : require\n#define gl_BaseInstance gl_BaseInstanceARB\n");
				}
			}
		}
		return out.toString();
	}

	private static String read(String file) {
		String path = "/assets/extremehorizons/shaders/" + file;
		try (InputStream in = Shader.class.getResourceAsStream(path)) {
			if (in == null) {
				throw new IllegalStateException("missing shader " + path);
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new IllegalStateException("cannot read " + path, e);
		}
	}
}
