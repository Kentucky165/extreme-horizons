import dev.extremehorizons.compat.iris.ShaderPackFixes;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipFile;

/** R137: the mod's Bliss fixes applied to a pack zip without the game; with a second zip, compared file by file to it
 * (the old support zip: must come out the same). args: <pack zip> [<expected zip>] */
public class PackFixTest {
	public static void main(String[] a) throws Exception {
		ShaderPackFixes.log = System.out::println;
		int same = 0, differ = 0, fixedFiles = 0;
		try (ZipFile z = new ZipFile(a[0]); ZipFile ex = a.length > 1 ? new ZipFile(a[1]) : null) {
			var it = z.entries();
			while (it.hasMoreElements()) {
				var e = it.nextElement();
				if (e.isDirectory() || !(e.getName().endsWith(".fsh") || e.getName().endsWith(".vsh") || e.getName().endsWith(".glsl") || e.getName().endsWith(".csh"))) {
					continue;
				}
				String text = new String(z.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8);
				String out = ShaderPackFixes.apply(e.getName(), text);
				if (!out.equals(text)) {
					fixedFiles++;
				}
				if (ex != null) {
					var ee = ex.getEntry(e.getName());
					String want = ee == null ? null : new String(ex.getInputStream(ee).readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
					String got = out.replace("\r\n", "\n");
					if (want != null && want.equals(got)) {
						same++;
					} else {
						differ++;
						System.out.println("DIFFERS: " + e.getName());
					}
				}
			}
		}
		System.out.println("files changed " + fixedFiles + (a.length > 1 ? ", same as expected " + same + ", differ " + differ : ""));
	}
}
