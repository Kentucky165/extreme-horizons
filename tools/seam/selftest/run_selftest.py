#!/usr/bin/env python3
r"""
Synthetic self-test for ../compare.py.

  python run_selftest.py [--source <screenshot.png>]

Builds (under this folder):
  pairs/synth_{real,lod,levels}.png   full-res screenshot; lower-left ~40%x40% (wavy top edge) is the
                                      "LOD": horizontal median (kills thin vertical lines) + blur + darken,
                                      tinted with LV[0] in _levels. Real holes kept inside it (a 40x90
                                      "tree" and a 3 px "pole"), 20 pin holes where the tint is a no-op,
                                      plus non-tint changes in the real area (noise patch, recoloured box)
                                      that the mask must reject.
  pairs/synth4_*.png                  1280x720 crop, LOD band split into 4 x-bands = levels 0..3 with
                                      increasing blur/darkening/desaturation.
  frames/frame00..05.png              960x540 crops of a slow pan (2 px/frame right, 1 px/frame down):
                                      blob A (40x30, darker+blurred) on in frames 1,3,5 -> 5 toggles;
                                      blob B (24x22, flat darker) pops in at frame 3 and stays -> 1 change.
Then runs pair / flicker / report through the real CLI and checks the numbers against ground truth.
"""
import argparse
import json
import subprocess
import sys
from pathlib import Path

import numpy as np
from PIL import Image
from scipy import ndimage as ndi

HERE = Path(__file__).resolve().parent
TOOL = HERE.parent / "compare.py"
sys.path.insert(0, str(HERE.parent))
import compare as C  # noqa: E402

DEFAULT_SRC = HERE.parents[2] / "results" / "1008-213444-BG_plants_near2" / "near.png"  # <repo>/results/...
LV = C.LV


def save(a, p):
    Image.fromarray(np.clip(np.round(a), 0, 255).astype(np.uint8)).save(p)


def alter(img, med_w, sigma, dark, desat=0.0):
    """median over a 1 x med_w window (removes thin vertical lines), blur, darken, desaturate."""
    a = img.astype(np.float32)
    a = ndi.median_filter(a, size=(1, med_w, 1))
    a = np.stack([ndi.gaussian_filter(a[..., c], sigma) for c in range(3)], -1)
    a = a * dark
    if desat:
        y = C.luma(np.clip(a, 0, 255))[..., None]
        a = a * (1 - desat) + y * desat
    return a


def shade_field(H, W):
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    return 0.5 + 0.5 * np.sin(xx / 37.0) * np.cos(yy / 23.0)


def tint(lod_f, level_map, s):
    out = lod_f.copy()
    for k in range(4):
        sel = level_map == k
        out[sel] = (1 - C.TINT_MIX) * lod_f[sel] + C.TINT_MIX * (LV[k] * 255.0)[None, :] * s[sel][:, None]
    return out


def make_synth(src, d):
    real = C.load_rgb(src)
    H, W = real.shape[:2]
    yy, xx = np.mgrid[0:H, 0:W]
    gt = (xx < 0.4 * W) & (yy > 0.6 * H + 25 * np.sin(xx / 60.0))
    tree = (xx >= int(0.15 * W)) & (xx < int(0.15 * W) + 40) & (yy >= int(0.75 * H)) & (yy < int(0.75 * H) + 90)
    pole = (xx >= int(0.30 * W)) & (xx < int(0.30 * W) + 3) & (yy >= int(0.66 * H)) & (yy < int(0.90 * H))
    gt &= ~tree & ~pole
    lod_f = real.astype(np.float32)
    alt = alter(real, 7, 1.5, 0.78)
    lod_f[gt] = alt[gt]
    s = 0.4 + 0.6 * shade_field(H, W)
    rng = np.random.default_rng(1)
    gy, gx = np.nonzero(gt & (ndi.distance_transform_edt(gt) > 6))
    pick = rng.choice(gy.size, 20, replace=False)
    for i in pick:                                   # pin holes: tint changes nothing here
        lod_f[gy[i], gx[i]] = LV[0] * 255.0 * s[gy[i], gx[i]]
    lod = np.round(lod_f)
    lvl = np.where(gt, 0, -1)
    levels = tint(lod_f, lvl, s)
    # non-tint changes in the real area (animated texture / entity moved between captures)
    y0, x0 = int(0.8 * H), int(0.6 * W)
    levels[y0:y0 + 50, x0:x0 + 50] = np.clip(lod[y0:y0 + 50, x0:x0 + 50] + rng.integers(-25, 26, (50, 50, 3)), 0, 255)
    y1, x1 = int(0.55 * H), int(0.75 * W)
    levels[y1:y1 + 30, x1:x1 + 20] = (128, 128, 128)
    save(real, d / "synth_real.png")
    save(lod, d / "synth_lod.png")
    save(levels, d / "synth_levels.png")
    Image.fromarray(gt.astype(np.uint8) * 255).save(d / "gt_synth_mask.png")
    Yr, Yl = C.luma(real), C.luma(np.round(lod).astype(np.uint8))
    return {"gt": gt, "tree": tree, "pole": pole, "luma_diff_mean": float((Yl - Yr)[gt].mean()),
            "noise_box": (x0, y0, 50, 50), "gray_box": (x1, y1, 20, 30)}


def make_synth4(src, d):
    full = C.load_rgb(src)
    real = full[500:1220, 1100:2380].copy()
    H, W = real.shape[:2]
    yy, xx = np.mgrid[0:H, 0:W]
    gt = yy > 0.45 * H + 20 * np.sin(xx / 45.0)
    band = np.minimum((xx * 4) // W, 3)
    lvl = np.where(gt, band, -1)
    params = [(3, 0.6, 0.95, 0.0), (5, 1.0, 0.88, 0.0), (7, 1.6, 0.80, 0.3), (9, 2.4, 0.70, 0.5)]
    lod_f = real.astype(np.float32)
    for k, (mw, sg, dk, ds) in enumerate(params):
        alt = alter(real, mw, sg, dk, ds)
        sel = lvl == k
        lod_f[sel] = alt[sel]
    s = 0.4 + 0.6 * shade_field(H, W)
    levels = tint(lod_f, lvl, s)
    save(real, d / "synth4_real.png")
    save(lod_f, d / "synth4_lod.png")
    save(levels, d / "synth4_levels.png")
    return {"gt": gt, "lvl": lvl}


def make_frames(src, d):
    base = C.load_rgb(src).astype(np.float32)
    ax0, ay0, aw, ah = 1000, 800, 40, 30
    bx0, by0, bw, bh = 1400, 950, 24, 22
    blobA = alter(base[ay0 - 10:ay0 + ah + 10, ax0 - 10:ax0 + aw + 10].astype(np.uint8), 5, 2.0, 0.6)[10:-10, 10:-10]
    blobB = np.ones((bh, bw, 3), np.float32) * base[by0:by0 + bh, bx0:bx0 + bw].mean((0, 1)) * 0.85
    fw, fh = 960, 540
    for f in d.glob("frame*.png"):
        f.unlink()
    for k in range(6):
        b = base.copy()
        if k % 2 == 1:
            b[ay0:ay0 + ah, ax0:ax0 + aw] = blobA
        if k >= 3:
            b[by0:by0 + bh, bx0:bx0 + bw] = blobB
        ox, oy = 700 + 2 * k, 600 + k
        save(b[oy:oy + fh, ox:ox + fw], d / f"frame{k:02d}.png")
    return {"A": [ax0 - 700, ay0 - 600, ax0 - 700 + aw, ay0 - 600 + ah],
            "B": [bx0 - 700, by0 - 600, bx0 - 700 + bw, by0 - 600 + bh]}


def make_edge(src, d):
    """robustness inputs: misaligned + size-mismatched real, foreign tint palette, no LOD at all."""
    full = C.load_rgb(src).astype(np.float32)
    x, y, w, h = 800, 300, 640, 360
    lod_raw = full[y:y + h, x:x + w]
    real = full[y - 2:y - 2 + h, x - 3:x - 3 + w + 2]          # content offset 3 px / 2 px, 2 px wider
    yy, xx = np.mgrid[0:h, 0:w]
    gt = yy > 0.55 * h + 12 * np.sin(xx / 30.0)
    lod_f = lod_raw.copy()
    lod_f[gt] = alter(lod_raw.astype(np.uint8), 5, 1.2, 0.85)[gt]
    s = 0.4 + 0.6 * shade_field(h, w)
    lvl = np.where(gt, 1, -1)
    save(real, d / "mis_real.png")
    save(lod_f, d / "mis_lod.png")
    save(tint(lod_f, lvl, s), d / "mis_levels.png")
    # same scene, aligned, but a palette the tool does not know (blue) -> diff-only fallback
    save(lod_raw, d / "pal_real.png")
    save(lod_f, d / "pal_lod.png")
    pal = lod_f.copy()
    pal[gt] = 0.4 * lod_f[gt] + 0.6 * np.array([0.2, 0.4, 1.0], np.float32) * 255.0 * s[gt][:, None]
    save(pal, d / "pal_levels.png")
    # no LOD pixels at all
    save(lod_raw, d / "none_real.png")
    save(lod_raw, d / "none_lod.png")
    save(lod_raw, d / "none_levels.png")
    return {"gt": gt}


def make_static_frames(src, d):
    img = C.load_rgb(src)[200:470, 300:780]
    for f in d.glob("frame*.png"):
        f.unlink()
    for k in range(3):
        save(img, d / f"frame{k:02d}.png")


def run(cmd):
    print("\n$ " + " ".join(f'"{c}"' if " " in c else c for c in cmd), flush=True)
    r = subprocess.run(cmd, capture_output=True, text=True)
    print(r.stdout, end="")
    if r.returncode:
        print(r.stderr)
        raise SystemExit(f"command failed ({r.returncode})")
    return r


RESULTS = []


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok)))
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}  {detail}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--source", default=str(DEFAULT_SRC))
    a = ap.parse_args()
    pairs, frames = HERE / "pairs", HERE / "frames"
    pairs.mkdir(exist_ok=True)
    frames.mkdir(exist_ok=True)
    print("generating synthetic inputs ...", flush=True)
    g1 = make_synth(a.source, pairs)
    g4 = make_synth4(a.source, pairs)
    gf = make_frames(a.source, frames)

    py = sys.executable
    run([py, str(TOOL), "pair", str(pairs), "synth"])
    run([py, str(TOOL), "flicker", str(frames)])
    run([py, str(TOOL), "report", str(pairs)])

    print("\nchecks")
    # --- mask / levels against ground truth (library call, same code as the CLI) ---
    lod = C.load_rgb(pairs / "synth_lod.png")
    levels = C.load_rgb(pairs / "synth_levels.png")
    mask, level, info = C.build_lod_mask(lod, levels)
    gt = g1["gt"]
    iou = (mask & gt).sum() / float((mask | gt).sum())
    check("synth mask IoU vs ground truth >= 0.999", iou >= 0.999, f"IoU={iou:.5f} method={info['method']} "
          f"fit share={info['tint_fit_share']:.4f} filled={info['filled_holes_px']} removed={info['removed_small_px']}")
    check("tree hole (40x90) stays out of the mask", not (mask & g1["tree"]).any())
    check("3 px pole hole stays out of the mask", not (mask & g1["pole"]).any())
    x0, y0, w, h = g1["noise_box"]
    check("noise patch rejected", not mask[y0:y0 + h, x0:x0 + w].any())
    x0, y0, w, h = g1["gray_box"]
    check("recoloured box rejected", not mask[y0:y0 + h, x0:x0 + w].any())
    check("synth levels all L0", (level[mask] == 0).mean() > 0.999, f"L0 share={(level[mask] == 0).mean():.4f}")

    m = json.loads((pairs / "seam_synth" / "metrics.json").read_text())
    lodr, ring = m["regions"]["lod"], m["regions"]["control_ring"]
    dl = lodr["brightness"]["diff_mean"]
    check("LOD mean dLuma matches ground truth (+-0.5)", abs(dl - g1["luma_diff_mean"]) < 0.5,
          f"tool {dl:+.2f} vs gt {g1['luma_diff_mean']:+.2f}")
    check("LOD darker: dL* < -3", lodr["colour"]["dL_mean"] < -3, f"dL*={lodr['colour']['dL_mean']:+.2f}")
    check("LOD fine detail lost: HF fine ratio < 0.35", lodr["detail"]["hf_fine_ratio"] < 0.35,
          f"{lodr['detail']['hf_fine_ratio']:.3f}")
    check("LOD thin vertical lines lost: ratio < 0.3", lodr["edges"]["thin_vert_ratio"] < 0.3,
          f"{lodr['edges']['thin_vert_ratio']:.3f}")
    check("LOD strong edges reduced: ratio < 0.6", lodr["edges"]["strong_edge_ratio"] < 0.6,
          f"{lodr['edges']['strong_edge_ratio']:.3f}")
    check("ring px > 0", ring["px"] > 1000, f"{ring['px']} px")
    check("ring dE76 ~0 (< 0.05)", ring["colour"]["dE76_mean"] < 0.05, f"{ring['colour']['dE76_mean']:.4f}")
    check("ring dLuma ~0 (|x| < 0.05)", abs(ring["brightness"]["diff_mean"]) < 0.05,
          f"{ring['brightness']['diff_mean']:+.4f}")
    check("ring HF ratios ~1", abs(ring["detail"]["hf_fine_ratio"] - 1) < 0.01 and abs(ring["detail"]["hf_med_ratio"] - 1) < 0.01,
          f"fine {ring['detail']['hf_fine_ratio']:.4f} med {ring['detail']['hf_med_ratio']:.4f}")
    check("ring edge ratios ~1", abs(ring["edges"]["strong_edge_ratio"] - 1) < 0.01 and abs(ring["edges"]["thin_vert_ratio"] - 1) < 0.01,
          f"edges {ring['edges']['strong_edge_ratio']:.4f} thin {ring['edges']['thin_vert_ratio']:.4f}")
    check("ring tile corr ~1, SSIM ~1", ring["tiles"]["corr_median"] > 0.999 and ring["ssim_mean"] > 0.999,
          f"corr {ring['tiles']['corr_median']:.4f} ssim {ring['ssim_mean']:.4f}")
    check("no warnings on synth", not m["warnings"], str(m["warnings"]))
    tops_in = sum(1 for t in m["top_regions"] if t["mask_frac"] >= C.CROP_MIN_MASK_FRAC)
    check("8 crop regions, all on the LOD", len(m["top_regions"]) == 8 and tops_in == 8, f"{tops_in}/8")

    # --- synth4 levels ---
    lod4 = C.load_rgb(pairs / "synth4_lod.png")
    lev4 = C.load_rgb(pairs / "synth4_levels.png")
    mask4, level4, info4 = C.build_lod_mask(lod4, lev4)
    gt4 = g4["gt"]
    iou4 = (mask4 & gt4).sum() / float((mask4 | gt4).sum())
    acc = (level4[gt4 & mask4] == g4["lvl"][gt4 & mask4]).mean()
    check("synth4 mask IoU >= 0.999", iou4 >= 0.999, f"IoU={iou4:.5f}")
    check("synth4 level accuracy >= 0.995", acc >= 0.995, f"acc={acc:.5f}")
    m4 = json.loads((pairs / "seam_synth4" / "metrics.json").read_text())
    hf = [m4["regions"][f"L{k}"]["detail"]["hf_fine_ratio"] for k in range(4)]
    dls = [m4["regions"][f"L{k}"]["brightness"]["diff_mean"] for k in range(4)]
    dcs = [m4["regions"][f"L{k}"]["colour"]["dC_mean"] for k in range(4)]
    check("synth4 HF fine ratio falls with level", all(hf[i] > hf[i + 1] for i in range(3)), str([round(x, 3) for x in hf]))
    check("synth4 dLuma falls with level", all(dls[i] > dls[i + 1] for i in range(3)), str([round(x, 2) for x in dls]))
    check("synth4 desaturated levels L2/L3 have dC* < -2", dcs[2] < -2 and dcs[3] < -2, str([round(x, 2) for x in dcs]))

    # --- flicker ---
    fm = json.loads((frames / "flicker_out" / "metrics.json").read_text())
    gs = [(d["dx"], d["dy"]) for d in fm["global_shift_px"]]
    check("global pan recovered", gs == [(-2 * k, -k) for k in range(6)], str(gs))
    check("exactly 2 blobs", fm["n_blobs"] == 2, f"n_blobs={fm['n_blobs']}")

    def near(b, ref, tol=3):
        return all(abs(p - q) <= tol for p, q in zip(b, ref))

    bA = [b for b in fm["blobs"] if near(b["bbox"], gf["A"])]
    bB = [b for b in fm["blobs"] if near(b["bbox"], gf["B"])]
    check("blob A bbox found", bool(bA), f"gt {gf['A']} got {[b['bbox'] for b in fm['blobs']]}")
    if bA:
        check("blob A toggles 5x, reverting, transitions 1..5",
              bA[0]["max_toggles"] == 5 and bA[0]["reverting_share"] > 0.9 and bA[0]["transitions"] == [1, 2, 3, 4, 5],
              f"max_toggles={bA[0]['max_toggles']} reverting={bA[0]['reverting_share']:.2f} tr={bA[0]['transitions']}")
    check("blob B bbox found", bool(bB), f"gt {gf['B']}")
    if bB:
        check("blob B pops once (transition 3), not reverting",
              bB[0]["max_toggles"] == 1 and bB[0]["reverting_share"] < 0.1 and bB[0]["transitions"] == [3],
              f"max_toggles={bB[0]['max_toggles']} reverting={bB[0]['reverting_share']:.2f} tr={bB[0]['transitions']}")
    check("largest blob = A", fm["largest_blob"] and near(fm["largest_blob"]["bbox"], gf["A"]))
    rep = pairs / "seam_report.html"
    txt = rep.read_text(encoding="utf-8") if rep.is_file() else ""
    check("report html has both viewpoints + embedded images",
          "id='synth'" in txt and "id='synth4'" in txt and txt.count("data:image/jpeg;base64,") == 4,
          f"{rep.stat().st_size / 1e6:.1f} MB" if rep.is_file() else "missing")

    with Image.open(pairs / "seam_synth" / "flicker.gif") as gi:
        nfr = gi.n_frames
        dur = gi.info.get("duration")
    check("flicker.gif = 2 frames at 1 fps", nfr == 2 and dur == 1000, f"frames={nfr} duration={dur}")

    # --- robustness ---
    print("\nrobustness inputs ...", flush=True)
    edge, fstat = HERE / "edge", HERE / "frames_static"
    edge.mkdir(exist_ok=True)
    fstat.mkdir(exist_ok=True)
    ge = make_edge(a.source, edge)
    make_static_frames(a.source, fstat)
    run([py, str(TOOL), "pair", str(edge), "mis"])
    run([py, str(TOOL), "pair", str(edge), "mis", "--align", "--out", str(edge / "seam_mis_aligned")])
    run([py, str(TOOL), "pair", str(edge), "pal"])
    run([py, str(TOOL), "pair", str(edge), "none"])
    run([py, str(TOOL), "flicker", str(fstat)])
    print("\nrobustness checks")
    mm = json.loads((edge / "seam_mis" / "metrics.json").read_text())
    sh = mm["alignment"]["shift_px"]
    check("misalignment detected (dx=-3, dy=-2)", (sh["dx"], sh["dy"]) == (-3, -2), str(sh))
    check("size mismatch warned", any("sizes differ" in w for w in mm["warnings"]))
    check("unaligned: control ring flags it", any("control ring" in w for w in mm["warnings"]),
          f"ring dE76={mm['regions']['control_ring']['colour']['dE76_mean']:.2f}")
    ma = json.loads((edge / "seam_mis_aligned" / "metrics.json").read_text())
    check("--align: ring ~identical again", ma["alignment"]["applied"] and ma["regions"]["control_ring"]["colour"]["dE76_mean"] < 0.05,
          f"ring dE76={ma['regions']['control_ring']['colour']['dE76_mean']:.4f} size={ma['size']}")
    check("--align: levels = L1", (ma["mask"]["level_frac_of_mask"]["L1"] or 0) > 0.999, str(ma["mask"]["level_frac_of_mask"]))
    mp = json.loads((edge / "seam_pal" / "metrics.json").read_text())
    lodp = C.load_rgb(edge / "pal_lod.png")
    levp = C.load_rgb(edge / "pal_levels.png")
    maskp, _, infop = C.build_lod_mask(lodp, levp)
    ioup = (maskp & ge["gt"]).sum() / float((maskp | ge["gt"]).sum())
    check("unknown palette -> diff_only fallback, mask still right", mp["mask"]["method"] == "diff_only" and ioup > 0.99,
          f"method={mp['mask']['method']} IoU={ioup:.4f}")
    mn = json.loads((edge / "seam_none" / "metrics.json").read_text())
    check("no LOD: empty mask, warning, outputs written",
          mn["mask"]["lod_px"] == 0 and any("no LOD" in w for w in mn["warnings"])
          and all((edge / "seam_none" / f).is_file() for f in ("diff_heat.png", "side_by_side.png", "crops.png", "flicker.gif")))
    fs = json.loads((fstat / "flicker_out" / "metrics.json").read_text())
    check("static identical frames: no toggles", fs["n_blobs"] == 0 and fs["toggle_px_frac"] == 0,
          f"blobs={fs['n_blobs']} frac={fs['toggle_px_frac']}")

    nf = sum(1 for _, ok in RESULTS if not ok)
    print(f"\n{len(RESULTS) - nf}/{len(RESULTS)} checks passed")
    return 1 if nf else 0


if __name__ == "__main__":
    sys.exit(main())
