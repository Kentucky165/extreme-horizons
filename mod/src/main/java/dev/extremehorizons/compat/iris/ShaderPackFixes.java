package dev.extremehorizons.compat.iris;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * R137: fixes to shaderpacks, applied as Iris reads the pack's files (IncludeGraphMixin) - no special pack to download.
 * The fixes were the "Bliss Extreme Horizons Support.zip" (tools/bliss_eh_pack.py, R97-R116): real water reflecting
 * the LOD world, the cut-out alpha of 26.1's mipmaps, the player lit where it is in third person, contact shadows off
 * the depth buffer's own steps, water fog in caves, LOD water reflections, no End storm wall. They are text edits to
 * named files; each is found as written or, in a newer version of the pack, with any spacing (token by token), and is
 * left out with a line in the log when the code it fixes is not there. A pack that already carries them (the old
 * support zip) is left as it is. Pure Java (tools/packfix_test runs it on the packs without the game).
 */
public final class ShaderPackFixes {
	/** what the old support zip's edits all say: a pack with it has the fixes already */
	static final String MARKER = "Bliss Extreme Horizons Support";

	record Fix(String file, String name, String group, String old, String with, Pattern loose) {
	}

	private static volatile List<Fix> fixes;
	/** where log lines go (the mod: its logger; tests: stdout) */
	public static volatile Consumer<String> log = s -> {
	};
	/** off: packs as they are (EhConfig.shaderPackFixes) */
	public static volatile boolean enabled = true;
	/** harness (R143): fix names left out at the next pack load (A/B of single fixes) */
	public static volatile java.util.Set<String> disabled = java.util.Set.of();
	/** per pack file: the fixes applied there at the last read ("file: a, b; not found: c"), for the log and the harness */
	public static final ConcurrentHashMap<String, String> report = new ConcurrentHashMap<>();

	private ShaderPackFixes() {
	}

	/** the fixes of one file of a pack, if it has any: {@code path} is the file's path in the pack (any separator) */
	public static String apply(String path, String text) {
		if (!enabled || text == null) {
			return text;
		}
		String p = path.replace('\\', '/');
		List<Fix> mine = null;
		java.util.Set<String> off = disabled;
		for (Fix f : fixes()) {
			if ((p.endsWith("/" + f.file) || p.equals(f.file)) && !off.contains(f.name)) {
				if (mine == null) {
					mine = new ArrayList<>();
				}
				mine.add(f);
			}
		}
		if (mine == null) {
			return text;
		}
		if (text.contains(MARKER)) {
			report.put(p, "already in the pack");
			return text;
		}
		String s = text.replace("\r\n", "\n");
		List<String> done = new ArrayList<>(), missing = new ArrayList<>();
		// a group's fixes need each other (one declares what another uses): all of them or none (Bliss 2.0.4 had the
		// first cut-out edit's code and not the second's: alone it named a variable nothing declared)
		java.util.LinkedHashMap<String, List<Fix>> groups = new java.util.LinkedHashMap<>();
		for (Fix f : mine) {
			groups.computeIfAbsent(f.group, k -> new ArrayList<>()).add(f);
		}
		for (List<Fix> g : groups.values()) {
			// each fix by name: its ways in order (bliss.fix, then bliss-newer.fix for code that moved), the first that fits
			java.util.LinkedHashMap<String, List<Fix>> byName = new java.util.LinkedHashMap<>();
			for (Fix f : g) {
				byName.computeIfAbsent(f.name, k -> new ArrayList<>()).add(f);
			}
			String t = s;
			List<String> names = new ArrayList<>();
			for (var e : byName.entrySet()) {
				String[] r = null;
				int way = 0;
				for (Fix f : e.getValue()) {
					r = applyOne(f, t);
					if (r != null) {
						break;
					}
					way++;
				}
				if (r == null) {
					t = null;
					break;
				}
				t = r[0];
				names.add(e.getKey() + (way > 0 ? " (newer)" : "") + r[1]);
			}
			if (t != null) {
				s = t;
				done.addAll(names);
			} else {
				missing.addAll(byName.keySet());
			}
		}
		// the file as the pack names it (a fix by file name alone, like dh_shadow.vsh, can match one per dimension)
		int sh = p.lastIndexOf("shaders/");
		String line = (sh >= 0 ? p.substring(sh + 8) : mine.get(0).file) + ": " + (done.isEmpty() ? "-" : String.join(", ", done)) + (missing.isEmpty() ? "" : "; not in this version: "
			+ String.join(", ", missing));
		report.put(p, line);
		log.accept("shaderpack fixes " + line);
		return s;
	}

	/** {text with the fix in, "" or " (respaced)"}, or null where its code is not there exactly once */
	private static String[] applyOne(Fix f, String s) {
		int at = s.indexOf(f.old);
		if (at >= 0 && s.indexOf(f.old, at + 1) < 0) {
			return new String[] {s.substring(0, at) + f.with + s.substring(at + f.old.length()), ""};
		}
		Matcher m = f.loose.matcher(s);
		if (m.find()) {
			int start = m.start(), end = m.end();
			if (!m.find()) {
				return new String[] {s.substring(0, start) + f.with + s.substring(end), " (respaced)"};
			}
		}
		return null;
	}

	static List<Fix> fixes() {
		List<Fix> f = fixes;
		if (f == null) {
			synchronized (ShaderPackFixes.class) {
				if (fixes == null) {
					List<Fix> all = new ArrayList<>(load("/assets/extremehorizons/packfix/bliss.fix"));
					all.addAll(load("/assets/extremehorizons/packfix/bliss-newer.fix"));
					// R143: Solas' straight line where the real chunks end (low sun)
					all.addAll(load("/assets/extremehorizons/packfix/solas.fix"));
					// S4: Bloop blends its real terrain into the LOD colour at the render distance (black bands)
					all.addAll(load("/assets/extremehorizons/packfix/bloop.fix"));
					// Mellow starts its LOD water 6 blocks before its real water ends: both drawn there, a ring on the sea
					all.addAll(load("/assets/extremehorizons/packfix/mellow.fix"));
					fixes = all;
				}
				f = fixes;
			}
		}
		return f;
	}

	/** "@@ fix <file> <name>\n<old>\n@@ with\n<new>\n@@ end\n" blocks (tools/packfix_gen.py) */
	static List<Fix> load(String resource) {
		List<Fix> out = new ArrayList<>();
		try (InputStream in = ShaderPackFixes.class.getResourceAsStream(resource)) {
			if (in == null) {
				return out;
			}
			// git on Windows may check the file out with CRLF: the blocks are found by "\n@@ ..." lines
			String t = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
			int i = 0;
			while ((i = t.indexOf("@@ fix ", i)) >= 0) {
				int nl = t.indexOf('\n', i);
				String[] head = t.substring(i + 7, nl).trim().split(" ");
				int w = t.indexOf("\n@@ with\n", nl);
				int e = t.indexOf("\n@@ end\n", w);
				String old = t.substring(nl + 1, w), with = t.substring(w + 9, e);
				out.add(new Fix(head[0], head[1], head.length > 2 ? head[2] : head[1], old, with, loosePattern(old)));
				i = e + 8;
			}
		} catch (Exception ex) {
			log.accept("shaderpack fixes could not be read: " + ex);
		}
		return out;
	}

	private static final Pattern TOKEN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*|[0-9]+(?:\\.[0-9]*)?(?:[eE][-+]?[0-9]+)?[fF]?|\\S");

	/** the code token by token, any spacing between (none needed between symbols, some between words) */
	static Pattern loosePattern(String code) {
		StringBuilder re = new StringBuilder();
		Matcher m = TOKEN.matcher(code);
		String prev = null;
		while (m.find()) {
			String tok = m.group();
			if (prev != null) {
				boolean words = Character.isLetterOrDigit(prev.charAt(prev.length() - 1)) && Character.isLetterOrDigit(tok.charAt(0));
				re.append(words ? "\\s+" : "\\s*");
			}
			re.append(Pattern.quote(tok));
			prev = tok;
		}
		return Pattern.compile(re.toString());
	}
}
