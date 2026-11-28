"""R137: the Bliss fixes of tools/bliss_eh_pack.py as data for the mod (assets/extremehorizons/packfix/bliss.fix): the
mod applies them to any Bliss pack as Iris reads its files (IncludeGraphMixin, ShaderPackFixes). Rerun after editing
bliss_eh_pack.py. usage: python tools/packfix_gen.py"""
import os
src = open(os.path.join(os.path.dirname(__file__), 'bliss_eh_pack.py'), encoding='utf-8').read()
src = src[:src.index('with zipfile.ZipFile(src)')].replace('src, dst = sys.argv[1], sys.argv[2]', '')
ns = {}
exec(src, ns)
P = []  # (file, name, old, new) in the order bliss_eh_pack.py applies them
# fixes that need each other (one defines what the other uses) share a group: all of a group or none of it (Bliss 2.0.4
# had the first cut-out edit's code and not the second's: alone it named a variable nothing declared)
GROUP = {'end-storm-off': 'storm', 'late-opaque-depth': 'late', 'contact-shadow-steps': 'contact', 'cutout-alpha-0.5': 'cutout',
         'cutout-texture-alpha': 'cutout', 'lod-water-trace-start': 'trace', 'lod-water-trace-hit': 'trace', 'lod-water-cave-sky': 'cave',
         'lod-water-cave-sun': 'cave', 'water-reflects-lods-helpers': 'reflect', 'water-reflects-lods': 'reflect'}
P.append(('lib/settings.glsl', 'end-storm-off', ns['STORM_ON'], ns['STORM_OFF']))
P.append(('dimensions/composite1.fsh', 'late-opaque-depth', ns['LATE_OLD'], ns['LATE_NEW']))
P.append(('dimensions/composite1.fsh', 'contact-shadow-steps', ns['SSRT_OLD'], ns['SSRT_NEW']))
P.append(('dimensions/all_solid.fsh', 'cutout-alpha-0.5', ns['ALPHA_OLD'], ns['ALPHA_NEW']))
P.append(('dimensions/all_solid.fsh', 'cutout-texture-alpha', ns['TEX_OLD'], ns['TEX_NEW']))
for i, (o, n) in enumerate(((ns['FOGT_FN_OLD'], ns['FOGT_FN_NEW']), (ns['FOGT_SH_OLD'], ns['FOGT_SH_NEW']), (ns['FOGT_LM_OLD'], ns['FOGT_LM_NEW']),
                            (ns['FOGT_CALL_OLD'], ns['FOGT_CALL_NEW']))):
    P.append(('dimensions/fogBehindTranslucent_pass.fsh', 'water-fog-' + str(i + 1), o, n))
P.append(('dimensions/DH_translucent.fsh', 'lod-water-trace-start', ns['DHW_DECL_OLD'], ns['DHW_DECL_NEW']))
P.append(('dimensions/DH_translucent.fsh', 'lod-water-trace-hit', ns['DHW_OLD'], ns['DHW_NEW']))
P.append(('dimensions/DH_translucent.fsh', 'lod-water-cave-sky', ns['DHW_SKY_OLD'], ns['DHW_SKY_NEW']))
P.append(('dimensions/DH_translucent.fsh', 'lod-water-cave-sun', ns['DHW_SUN_OLD'], ns['DHW_SUN_NEW']))
P.append(('dimensions/all_translucent.fsh', 'water-reflects-lods-helpers', ns['OLD_HEADER'], ns['HELPERS']))
P.append(('dimensions/all_translucent.fsh', 'water-reflects-lods', ns['OLD_SSR'], ns['NEW_SSR']))
out = []
for f, name, o, n in P:
    for t in (o, n):
        assert '\n@@' not in t and not t.startswith('@@'), name
    group = GROUP.get(name, 'fog' if name.startswith('water-fog-') else name)
    out.append('@@ fix ' + f + ' ' + name + ' ' + group + '\n' + o + '\n@@ with\n' + n + '\n@@ end\n')
dst = os.path.join(os.path.dirname(__file__), '..', 'mod', 'src', 'main', 'resources', 'assets', 'extremehorizons', 'packfix', 'bliss.fix')
open(dst, 'w', encoding='utf-8', newline='\n').write(
    '# R137 Bliss fixes, made by tools/packfix_gen.py from tools/bliss_eh_pack.py - do not edit by hand\n' + ''.join(out))
print('wrote', len(P), 'fixes')
