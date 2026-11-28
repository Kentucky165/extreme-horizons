package dev.extremehorizons.gen;

import dev.extremehorizons.ExtremeHorizons;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * Night 2: a seed sampler's density trees with a class of their own at every position. The lean nodes (DensityWrap
 * LAdd, LMul, the caches, ...) are each one class shared by every node of that kind, so the call to a child is an
 * interface call that has seen dozens of classes (megamorphic: not inlined, an itable lookup every time) - and a probe
 * makes hundreds of them. Here every node of a cloneable kind becomes an instance of a hidden subclass holding a byte
 * for byte copy of its kind's compute method: that copy's call sites see one child class each, and the JIT inlines down
 * the tree. The same bytecode, the same arithmetic: the same bits (harness seedhash spec). The classes are per tree
 * position (the path from the root), shared by every thread's sampler - the trees are built alike - so each is compiled
 * once. Nodes of other kinds keep their class, their children are specialised in place. Anything unexpected: the tree
 * as it was (logged once).
 */
final class Specializer {
	/** the kinds that get a class per position: their compute calls no private method by invokespecial (checked) */
	private static final java.util.Set<Class<?>> KINDS = java.util.Set.of(DensityWrap.LAdd.class, DensityWrap.LMul.class, DensityWrap.LMin.class,
		DensityWrap.LMax.class, DensityWrap.LAbs.class, DensityWrap.LSquare.class, DensityWrap.LCube.class, DensityWrap.LNegative.class,
		DensityWrap.LInvert.class, DensityWrap.LSqueeze.class, DensityWrap.LClamp.class, DensityWrap.LTimes.class, DensityWrap.LPlus.class,
		DensityWrap.LRange.class, DensityWrap.PointCache.class, DensityWrap.Auto.class, DensityWrap.ColumnCache.class, DensityWrap.FShifted.class,
		DensityWrap.Interpolated.class, DensityWrap.FastTop.class, DensityWrap.FastSpline.class, DensityWrap.SplineNode.class);
	private static final String COMPUTE_DESC = "(Lnet/minecraft/world/level/levelgen/DensityFunction$FunctionContext;)D";

	/** harness A/B: trees specialised (read when a sampler is made) */
	static volatile boolean on = true;
	private static volatile boolean failed;
	private static final sun.misc.Unsafe U;

	static {
		sun.misc.Unsafe u = null;
		try {
			Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			f.setAccessible(true);
			u = (sun.misc.Unsafe) f.get(null);
		} catch (ReflectiveOperationException | RuntimeException e) {
			ExtremeHorizons.LOG.warn("density specialiser: no allocator ({}), trees left as they are", e.toString());
		}
		U = u;
	}

	/** position key -> its class (null value: the kind could not be copied) */
	private final Map<String, Class<?>> classes = new ConcurrentHashMap<>();
	/** per kind: its compute and private instance methods (empty: not copyable) */
	private static final Map<Class<?>, java.util.Optional<List<MethodModel>>> COMPUTE = new ConcurrentHashMap<>();
	/** per kind: its instance fields, superclasses' included */
	private static final Map<Class<?>, Field[]> FIELDS = new ConcurrentHashMap<>();
	int made;

	/** the tree specialised, or root itself when off or anything failed */
	DensityFunction specialize(DensityFunction root, String tree, IdentityHashMap<DensityFunction, DensityFunction> memo) {
		if (!on || failed || U == null || root == null) {
			return root;
		}
		try {
			return walk(root, tree, memo);
		} catch (Throwable t) {
			// (what was linked in before the failure is whole - a node joins its parent only once built - and computes
			// the same: the tree as it stands is right either way)
			failed = true;
			ExtremeHorizons.LOG.warn("density specialiser failed, trees left as they are", t);
			return root;
		}
	}

	private DensityFunction walk(DensityFunction f, String path, IdentityHashMap<DensityFunction, DensityFunction> memo) throws Exception {
		DensityFunction done = memo.get(f);
		if (done != null) {
			return done;
		}
		Class<?> k = f.getClass();
		if (k.getEnclosingClass() != DensityWrap.class || k.isHidden()) {
			memo.put(f, f); // the game's functions and anything else: left alone (and what is under them)
			return f;
		}
		Field[] fields = fields(k);
		Class<?> spec = KINDS.contains(k) ? classFor(path, k) : null;
		DensityFunction out = spec != null ? (DensityFunction) U.allocateInstance(spec) : f;
		memo.put(f, out);
		int i = 0;
		for (Field fd : fields) {
			Object v = fd.get(f);
			if (v instanceof DensityFunction child && !fd.getName().equals("original") && !fd.getName().equals("spline")) {
				v = walk(child, path + "/" + i, memo);
				if (out == f && v != child) {
					fd.set(f, v);
				}
			} else if (v instanceof DensityFunction[] arr) {
				// (SplineNode's values: an array of its own, specialised element by element)
				DensityFunction[] copy = new DensityFunction[arr.length];
				for (int e = 0; e < arr.length; e++) {
					copy[e] = walk(arr[e], path + "/" + i + "." + e, memo);
				}
				v = copy;
				if (out == f) {
					fd.set(f, v);
				}
			}
			if (out != f) {
				fd.set(out, v);
			}
			i++;
		}
		return out;
	}

	private static Field[] fields(Class<?> k) {
		return FIELDS.computeIfAbsent(k, c -> {
			List<Field> l = new ArrayList<>();
			for (Class<?> x = c; x != null && x != Object.class; x = x.getSuperclass()) {
				for (Field fd : x.getDeclaredFields()) {
					if (!Modifier.isStatic(fd.getModifiers())) {
						fd.setAccessible(true);
						l.add(fd);
					}
				}
			}
			return l.toArray(new Field[0]);
		});
	}

	private Class<?> classFor(String path, Class<?> kind) {
		String key = path + "#" + kind.getName();
		Class<?> c = classes.get(key);
		if (c == null) {
			c = classes.computeIfAbsent(key, x -> {
				try {
					Class<?> d = define(kind);
					if (d != null) {
						made++;
					}
					return d == null ? Void.class : d;
				} catch (Throwable t) {
					throw new IllegalStateException(t);
				}
			});
		}
		return c == Void.class ? null : c;
	}

	private static Class<?> define(Class<?> kind) throws Exception {
		ClassLoader loader = kind.getClassLoader();
		ClassDesc kindDesc = ClassDesc.of(kind.getName()), self = ClassDesc.of(kind.getName() + "$Spec");
		// (the new class's place in the hierarchy for the stack maps of the copied code; everything else by loading)
		ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(ClassHierarchyResolver.of(java.util.List.of(), Map.of(self, kindDesc))
			.orElse(ClassHierarchyResolver.ofClassLoading(loader).cached())));
		List<MethodModel> methods = COMPUTE.computeIfAbsent(kind, k -> {
			try (java.io.InputStream in = loader.getResourceAsStream(k.getName().replace('.', '/') + ".class")) {
				if (in == null) {
					return java.util.Optional.empty();
				}
				ClassModel cm = cf.parse(in.readAllBytes());
				// compute and the class's private instance methods (Interpolated.corner): copied together, compute's calls to
				// them going to the copies - a call into the shared method would carry the shared method's profile
				List<MethodModel> l = new ArrayList<>();
				for (MethodModel m : cm.methods()) {
					boolean compute = m.methodName().equalsString("compute") && m.methodType().equalsString(COMPUTE_DESC);
					boolean priv = (m.flags().flagsMask() & (ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC)) == ClassFile.ACC_PRIVATE
						&& !m.methodName().stringValue().startsWith("<");
					if ((compute || priv) && m.code().isPresent()) {
						if (compute) {
							l.add(0, m);
						} else {
							l.add(m);
						}
					}
				}
				return l.isEmpty() || !l.get(0).methodName().equalsString("compute") ? java.util.Optional.empty() : java.util.Optional.of(l);
			} catch (java.io.IOException e) {
				return java.util.Optional.empty();
			}
		}).orElse(null);
		if (methods == null) {
			return null;
		}
		java.util.Set<String> priv = new java.util.HashSet<>();
		for (MethodModel m : methods.subList(1, methods.size())) {
			priv.add(m.methodName().stringValue() + m.methodType().stringValue());
		}
		boolean[] bad = {false};
		java.lang.classfile.CodeTransform redirect = (cob, e) -> {
			if (e instanceof InvokeInstruction ii && ii.owner().asSymbol().equals(kindDesc) && priv.contains(ii.name().stringValue() + ii.type().stringValue())) {
				cob.invoke(ii.opcode(), self, ii.name().stringValue(), ii.typeSymbol(), false);
			} else {
				if (e instanceof InvokeInstruction ii && ii.opcode() == Opcode.INVOKESPECIAL) {
					bad[0] = true; // (a private call this cannot follow: not from a subclass)
				}
				cob.with(e);
			}
		};
		byte[] bytes = cf.build(self, cb -> {
			cb.withFlags(ClassFile.ACC_FINAL | ClassFile.ACC_SYNTHETIC);
			cb.withSuperclass(kindDesc);
			for (MethodModel m : methods) {
				cb.transformMethod(m, java.lang.classfile.MethodTransform.transformingCode(redirect));
			}
		});
		if (bad[0]) {
			return null;
		}
		MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(DensityWrap.class, MethodHandles.lookup());
		return lookup.defineHiddenClass(bytes, true, MethodHandles.Lookup.ClassOption.NESTMATE).lookupClass();
	}
}
