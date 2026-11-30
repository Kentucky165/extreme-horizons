package dev.extremehorizons.core;

import java.io.InputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import net.fabricmc.loader.api.FabricLoader;

/**
 * R150: before any of the game's classes load (EhMixinPlugin.onLoad), every hook this mod puts into the game, Sodium and
 * Iris is looked up in the classes actually installed - each mixin's target class, @Shadow / @Accessor / @Invoker member,
 * injector target method and INVOKE / FIELD @At, and every call from the mod's own code into Sodium or Iris. A newer
 * Sodium or Iris that changed one of them used to crash the game at startup (a mixin error, or a missing method later);
 * now the mod turns all its hooks off, the game starts, and a screen says what to do (ui/StartupProblemScreen). The same
 * lookups as tools/mixincheck/MixinCheck.java (which checks jars before a release), reading the classes through the
 * class loader. What it cannot tell it lets through; a hook that still fails is caught by EhMixinErrors.
 */
public final class HookCheck {
	/** what did not fit (one line each); empty = all hooks fit */
	public static final List<String> problems = Collections.synchronizedList(new ArrayList<>());
	/**
	 * calls from the mod's own (non-mixin) code into Sodium / Iris that are not there: logged, never blocking - that code
	 * picks its Sodium version's path at run time (SodiumCompat: 0.8's RenderSection.getFlags is not in 0.9 and never
	 * called there), which a look at the bytes cannot tell
	 */
	public static final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
	/** the check itself could not run (a bug in it): logged, never blocks */
	public static volatile String failed;
	public static int mixins, members, links;
	public static long nanos;

	private static ClassLoader loader;
	private static final Map<String, Optional<ClassModel>> CLASSES = new HashMap<>();

	private HookCheck() {
	}

	/**
	 * R151: world generation mods not supported yet (name + version), with the same screen: Terralith (support almost
	 * done). Officially supported: Big Globe, Tectonic (and the game's own worlds)
	 */
	public static final List<String> unsupported = Collections.synchronizedList(new ArrayList<>());
	/** mod id -> name, not supported yet */
	private static final String[][] NOT_YET = {{"terralith", "Terralith"}};

	/** does anything keep the mod from running (the hooks are off, play is blocked)? */
	public static boolean blocked() {
		return !problems.isEmpty() || !unsupported.isEmpty();
	}

	private static void checkUnsupported() {
		// (our own test instances: a file in the config folder lets them run anyway)
		try {
			if (Files.exists(FabricLoader.getInstance().getConfigDir().resolve("extremehorizons-dev-allow-unsupported"))) {
				return;
			}
		} catch (Throwable t) {
			// checked anyway
		}
		for (String[] m : NOT_YET) {
			FabricLoader.getInstance().getModContainer(m[0]).ifPresent(c -> unsupported.add(m[1] + " " + c.getMetadata().getVersion().getFriendlyString()));
		}
	}

	/** a problem found after the check (a mixin that failed anyway, an exception at startup) */
	public static void add(String problem) {
		if (problems.size() < 50) {
			problems.add(problem);
		}
	}

	/**
	 * @param applies the plugin's own decision per mixin class name (installed mod, Sodium version) - mixins that would
	 *                not apply are not checked
	 */
	static void run(ClassLoader cl, Predicate<String> applies) {
		long t0 = System.nanoTime();
		loader = cl;
		try {
			checkUnsupported();
		} catch (Throwable t) {
			// (never blocks by mistake)
		}
		try {
			String json = new String(read("extremehorizons.mixins.json"), java.nio.charset.StandardCharsets.UTF_8);
			String pkg = json.replaceAll("(?s).*\"package\"\\s*:\\s*\"([^\"]+)\".*", "$1");
			var m = java.util.regex.Pattern.compile("\"([A-Za-z0-9_.$]+)\"").matcher(
				json.replaceAll("(?s)\"(package|plugin|minVersion|compatibilityLevel|refmap)\"\\s*:\\s*\"[^\"]*\"", ""));
			Set<String> skip = Set.of("client", "server", "mixins", "injectors", "required", "defaultRequire");
			while (m.find()) {
				String n = m.group(1);
				if (skip.contains(n)) {
					continue;
				}
				String full = pkg + "." + n;
				if (!applies.test(full)) {
					continue;
				}
				byte[] b = read(full.replace('.', '/') + ".class");
				if (b == null) {
					continue;
				}
				mixins++;
				checkMixin(n, ClassFile.of().parse(b));
			}
			links(applies);
			if (selfTest()) {
				problems.add("self-test: Sodium's SodiumClientMod.ehSelfTest() is missing (a pretend problem, harness)");
			}
		} catch (Throwable t) {
			failed = t.toString();
		}
		CLASSES.clear();
		nanos = System.nanoTime() - t0;
	}

	/** harness: a file in the config folder makes the check report a problem (the screen and the block, tested for real) */
	private static boolean selfTest() {
		try {
			return Files.exists(FabricLoader.getInstance().getConfigDir().resolve("extremehorizons-selftest-hookcheck"));
		} catch (Throwable t) {
			return false;
		}
	}

	private static byte[] read(String resource) {
		try (InputStream in = loader.getResourceAsStream(resource)) {
			return in == null ? null : in.readAllBytes();
		} catch (Exception e) {
			return null;
		}
	}

	private static ClassModel cls(String internal) {
		return CLASSES.computeIfAbsent(internal, k -> {
			byte[] b = read(k + ".class");
			try {
				return b == null ? Optional.empty() : Optional.of(ClassFile.of().parse(b));
			} catch (Exception e) {
				return Optional.empty();
			}
		}).orElse(null);
	}

	/** every call / field access from the mod's own classes into Sodium or Iris: is the member still there? */
	private static void links(Predicate<String> applies) throws Exception {
		var mod = FabricLoader.getInstance().getModContainer("extremehorizons");
		if (mod.isEmpty()) {
			return;
		}
		Set<String> seen = new HashSet<>();
		for (Path root : mod.get().getRootPaths()) {
			Path base = root.resolve("dev/extremehorizons");
			if (!Files.isDirectory(base)) {
				continue;
			}
			List<Path> files;
			try (var s = Files.walk(base)) {
				files = s.filter(p -> p.toString().endsWith(".class")).toList();
			}
			for (Path p : files) {
				String rel = root.relativize(p).toString().replace('\\', '/');
				String cn = rel.substring(0, rel.length() - 6).replace('/', '.');
				// a mixin the plugin leaves out (the other Sodium version's, a mod not installed) is never loaded
				if (cn.contains(".mixin.") && !applies.test(cn.contains("$") ? cn.substring(0, cn.indexOf('$')) : cn)) {
					continue;
				}
				ClassModel cm = ClassFile.of().parse(Files.readAllBytes(p));
				for (MethodModel mm : cm.methods()) {
					if (mm.code().isEmpty()) {
						continue;
					}
					for (CodeElement ce : mm.code().get()) {
						String owner = null, n = null, d = null;
						boolean field = false;
						if (ce instanceof InvokeInstruction ii) {
							owner = ii.owner().asInternalName();
							n = ii.name().stringValue();
							d = ii.typeSymbol().descriptorString();
						} else if (ce instanceof FieldInstruction fi) {
							owner = fi.owner().asInternalName();
							n = fi.name().stringValue();
							d = fi.typeSymbol().descriptorString();
							field = true;
						}
						if (owner == null || !(owner.startsWith("net/caffeinemc/") || owner.startsWith("net/irisshaders/"))) {
							continue;
						}
						String key = owner + "." + n + d;
						if (!seen.add(key)) {
							continue;
						}
						if (cls(owner) == null) {
							continue; // a class of a mod not installed: the code is not reached (guarded by isModLoaded)
						}
						links++;
						if (!hasMember(owner, n, d, field, new HashSet<>())) {
							// (a mixin's calls block: mixins are split by Sodium version already; other code only warns)
							(cn.contains(".mixin.") ? problems : warnings).add(cn + " calls " + (field ? "field " : "method ")
								+ owner.replace('/', '.') + "." + n + " - not there");
						}
					}
				}
			}
		}
	}

	private static List<Annotation> annos(java.lang.classfile.AttributedElement el) {
		List<Annotation> l = new ArrayList<>();
		el.findAttribute(Attributes.runtimeInvisibleAnnotations()).ifPresent(a -> l.addAll(a.annotations()));
		el.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent(a -> l.addAll(a.annotations()));
		return l;
	}

	private static String simple(Annotation a) {
		String s = a.className().stringValue();
		return s.substring(s.lastIndexOf('/') + 1, s.length() - 1);
	}

	private static AnnotationValue el(Annotation a, String name) {
		for (AnnotationElement e : a.elements()) {
			if (e.name().stringValue().equals(name)) {
				return e.value();
			}
		}
		return null;
	}

	private static List<AnnotationValue> list(AnnotationValue v) {
		if (v == null) {
			return List.of();
		}
		return v instanceof AnnotationValue.OfArray arr ? arr.values() : List.of(v);
	}

	private static String str(AnnotationValue v) {
		return v instanceof AnnotationValue.OfString s ? s.stringValue() : null;
	}

	private static int intOr(AnnotationValue v, int d) {
		return v instanceof AnnotationValue.OfInt i ? i.intValue() : d;
	}

	private static String pretty(String internal) {
		return internal.substring(internal.lastIndexOf('/') + 1);
	}

	private static void checkMixin(String name, ClassModel mixin) {
		List<String> targets = new ArrayList<>();
		boolean pseudo = false;
		for (Annotation a : annos(mixin)) {
			if (simple(a).equals("Pseudo")) {
				pseudo = true;
			}
			if (simple(a).equals("Mixin")) {
				for (AnnotationValue v : list(el(a, "value"))) {
					if (v instanceof AnnotationValue.OfClass c) {
						String d = c.className().stringValue();
						targets.add(d.substring(1, d.length() - 1));
					}
				}
				for (AnnotationValue v : list(el(a, "targets"))) {
					targets.add(str(v).replace('.', '/'));
				}
			}
		}
		for (String t : targets) {
			ClassModel tc = cls(t);
			if (tc == null) {
				if (!pseudo) {
					problems.add(name + ": class " + t.replace('/', '.') + " is gone");
				}
				continue;
			}
			for (FieldModel f : mixin.fields()) {
				for (Annotation a : annos(f)) {
					if (simple(a).equals("Shadow")) {
						members++;
						String fn = f.fieldName().stringValue(), fd = f.fieldType().stringValue();
						FieldModel tf = findField(tc, fn);
						if (tf == null || !tf.fieldType().stringValue().equals(fd)) {
							problems.add(name + ": field " + pretty(t) + "." + fn + (tf == null ? " is gone" : " changed type"));
						}
					}
				}
			}
			for (MethodModel mm : mixin.methods()) {
				for (Annotation a : annos(mm)) {
					checkMethodAnno(name, t, tc, mm, a, pseudo);
				}
			}
		}
	}

	private static boolean hasMember(String owner, String n, String d, boolean field, Set<String> visited) {
		if (!visited.add(owner)) {
			return false;
		}
		ClassModel c = cls(owner);
		if (c == null) {
			// a supertype the loader has no bytes for (the JDK's): taken as fine - only Sodium / Iris members are asked
			return true;
		}
		if (field) {
			for (FieldModel f : c.fields()) {
				if (f.fieldName().stringValue().equals(n) && f.fieldType().stringValue().equals(d)) {
					return true;
				}
			}
		} else {
			for (MethodModel m : c.methods()) {
				if (m.methodName().stringValue().equals(n) && desc(m).equals(d)) {
					return true;
				}
			}
		}
		if (c.superclass().isPresent() && hasMember(c.superclass().get().asInternalName(), n, d, field, visited)) {
			return true;
		}
		for (var i : c.interfaces()) {
			if (hasMember(i.asInternalName(), n, d, field, visited)) {
				return true;
			}
		}
		return false;
	}

	private static FieldModel findField(ClassModel c, String n) {
		for (ClassModel k = c; k != null; k = k.superclass().map(s -> cls(s.asInternalName())).orElse(null)) {
			for (FieldModel f : k.fields()) {
				if (f.fieldName().stringValue().equals(n)) {
					return f;
				}
			}
		}
		return null;
	}

	private static List<MethodModel> methodsNamed(ClassModel c, String n, boolean supers) {
		List<MethodModel> l = new ArrayList<>();
		for (ClassModel k = c; k != null; k = supers ? k.superclass().map(s -> cls(s.asInternalName())).orElse(null) : null) {
			for (MethodModel m : k.methods()) {
				if (m.methodName().stringValue().equals(n)) {
					l.add(m);
				}
			}
			if (!supers) {
				break;
			}
		}
		return l;
	}

	private static String desc(MethodModel m) {
		return m.methodType().stringValue();
	}

	private static void checkMethodAnno(String name, String t, ClassModel tc, MethodModel mm, Annotation a, boolean pseudo) {
		String kind = simple(a);
		String handler = mm.methodName().stringValue();
		String hd = desc(mm);
		// require = 0 / @Pseudo: the hook may miss (Mixin lets it), nothing to report
		boolean hard = !pseudo && intOr(el(a, "require"), 1) != 0;
		switch (kind) {
			case "Shadow" -> {
				members++;
				String n = handler.startsWith("shadow$") ? handler.substring(7) : handler;
				if (methodsNamed(tc, n, true).stream().noneMatch(x -> desc(x).equals(hd))) {
					problems.add(name + ": method " + pretty(t) + "." + n + " is gone or changed");
				}
			}
			case "Accessor" -> {
				members++;
				String n = str(el(a, "value"));
				if (n == null) {
					n = handler.replaceFirst("^(get|set|is)", "");
					n = Character.toLowerCase(n.charAt(0)) + n.substring(1);
				}
				FieldModel f = findField(tc, n);
				if (f == null && !n.equals(n.toLowerCase())) {
					f = findField(tc, n.toUpperCase());
				}
				if (f == null) {
					problems.add(name + ": field " + pretty(t) + "." + n + " is gone");
				}
			}
			case "Invoker" -> {
				members++;
				String n = str(el(a, "value"));
				if (n == null) {
					n = handler.replaceFirst("^(call|invoke|new|create)", "");
					n = Character.toLowerCase(n.charAt(0)) + n.substring(1);
				}
				if (methodsNamed(tc, n, true).stream().noneMatch(x -> desc(x).equals(hd))) {
					problems.add(name + ": method " + pretty(t) + "." + n + " is gone or changed");
				}
			}
			case "Inject", "WrapMethod", "Redirect", "WrapOperation", "ModifyArg", "ModifyArgs", "ModifyVariable", "ModifyReturnValue",
				"ModifyExpressionValue", "ModifyConstant", "WrapWithCondition" -> {
				members++;
				List<MethodModel> matched = new ArrayList<>();
				for (AnnotationValue sel : list(el(a, "method"))) {
					String s = str(sel);
					if (s == null) {
						continue;
					}
					if (s.startsWith("L") && s.contains(";")) {
						s = s.substring(s.indexOf(';') + 1);
					}
					String n = s.contains("(") ? s.substring(0, s.indexOf('(')) : s;
					String d = s.contains("(") ? s.substring(s.indexOf('(')) : null;
					boolean all = n.endsWith("*");
					String base = all ? n.substring(0, n.length() - 1) : n;
					List<MethodModel> found = n.equals("*") ? tc.methods()
						: methodsNamed(tc, base, false).stream().filter(x -> d == null || desc(x).equals(d)).toList();
					if (!all && d == null && found.size() > 1) {
						found = List.of(found.get(0));
					}
					if (found.isEmpty() && hard) {
						problems.add(name + ": method " + pretty(t) + "." + n + " is gone or changed");
					}
					matched.addAll(found);
				}
				if (matched.isEmpty() || !hard) {
					return;
				}
				if (kind.equals("Inject")) {
					var hp = MethodTypeDesc.ofDescriptor(hd).parameterList();
					int ci = -1;
					for (int i = 0; i < hp.size(); i++) {
						if (hp.get(i).descriptorString().contains("callback/CallbackInfo")) {
							ci = i;
							break;
						}
					}
					final int cif = ci;
					boolean ok = matched.stream().anyMatch(x -> {
						var tp = MethodTypeDesc.ofDescriptor(desc(x)).parameterList();
						return cif == 0 || (cif == tp.size() && tp.equals(hp.subList(0, cif)));
					});
					if (!ok) {
						problems.add(name + ": method " + pretty(t) + "." + matched.get(0).methodName().stringValue() + " changed its parameters");
					}
				}
				for (AnnotationValue av : list(el(a, "at"))) {
					if (av instanceof AnnotationValue.OfAnnotation oa) {
						checkAt(name, t, oa.annotation(), matched);
					}
				}
			}
			default -> {
			}
		}
	}

	private static void checkAt(String name, String t, Annotation at, List<MethodModel> in) {
		String v = str(el(at, "value"));
		String target = str(el(at, "target"));
		if (v == null || target == null || !(v.equals("INVOKE") || v.equals("FIELD") || v.equals("INVOKE_ASSIGN"))) {
			return;
		}
		String owner = target.startsWith("L") ? target.substring(1, target.indexOf(';')) : null;
		String rest = owner != null ? target.substring(target.indexOf(';') + 1) : target;
		String n, d;
		if (v.equals("FIELD")) {
			n = rest.contains(":") ? rest.substring(0, rest.indexOf(':')) : rest;
			d = rest.contains(":") ? rest.substring(rest.indexOf(':') + 1) : null;
		} else {
			n = rest.contains("(") ? rest.substring(0, rest.indexOf('(')) : rest;
			d = rest.contains("(") ? rest.substring(rest.indexOf('(')) : null;
		}
		for (MethodModel m : in) {
			var code = m.code();
			if (code.isEmpty()) {
				continue;
			}
			for (CodeElement ce : code.get()) {
				if (ce instanceof InvokeInstruction ii && !v.equals("FIELD")) {
					if (ii.name().stringValue().equals(n) && (d == null || ii.typeSymbol().descriptorString().equals(d))
						&& (owner == null || ii.owner().asInternalName().equals(owner))) {
						return;
					}
				}
				if (ce instanceof FieldInstruction fi && v.equals("FIELD")) {
					if (fi.name().stringValue().equals(n) && (d == null || fi.typeSymbol().descriptorString().equals(d))
						&& (owner == null || fi.owner().asInternalName().equals(owner))) {
						return;
					}
				}
			}
		}
		problems.add(name + ": the call to " + n + " inside " + pretty(t) + "." + in.get(0).methodName().stringValue() + " is gone");
	}
}
