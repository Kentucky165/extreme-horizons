#!/usr/bin/env python3
r"""
compare.py -- Extreme Horizons LOD seam / fidelity comparison (numpy + Pillow + scipy only).

Capture from the SAME camera position / angle / time / settings, per viewpoint <name>:
  <name>_real.png    large render distance, LODs off      (ground truth)
  <name>_lod.png     small render distance, LODs on
  <name>_levels.png  like _lod, LOD pixels tinted by the debug shader:
                     color = mix(color, LV[level]*(0.4+0.6*shade), 0.6)

Usage
  python compare.py pair    <dir> <name> [--out DIR] [--align]
        -> DIR (default <dir>/seam_<name>/): metrics.json, diff_heat.png, side_by_side.png,
           flicker.gif, crops.png, mask_levels.png (mask/level/ring/sky debug view)
  python compare.py flicker <frames_dir> [--out DIR] [--glob "frame*.png"]
        -> DIR (default <frames_dir>/flicker_out/): flicker_heat.png, flicker_crops.png, metrics.json
  python compare.py report  <dir> [--out report.html] [--link]
        runs `pair` for every <name> that has all three images, then writes one HTML
        (default <dir>/seam_report.html). Images are embedded as base64 JPEG (self-contained);
        --link references the full-res PNGs by relative path instead.

Conventions: every difference is lod - real, every ratio is lod / real
(1.0 = same, < 1 = the LOD has less of it). Luma = Rec.709 weights on the 0-255 sRGB values.

Masks (details in build_lod_mask / detect_sky):
  * LOD mask = pixels where _levels differs from _lod AND the change fits the tint model
    (levels = 0.4*lod + 0.6*LV[k]*s, s in [0.4, 1]) AND most changed pixels within a
    TINT_LOCAL_WIN window fit too -- this rejects animated textures, entities, particles that
    changed between the two captures (a few of those fit by chance). The level is the LV[k] that
    fits best, i.e. the hue/saturation of the recovered tint. If fewer than half of the
    changed pixels fit (shader changed, fog applied after the tint ...), it falls back to a
    plain diff threshold + nearest tint hue. Cleanup: drop blobs < LOD_MIN_BLOB_PX, fill
    holes <= LOD_MAX_HOLE_PX only (bigger holes are real geometry in front of the LOD,
    e.g. a near tree, and must stay out).
  * Sky is NOT "identical in real and lod": vanilla fog/sky colour depends on render
    distance, so it can differ between the captures, and "identical" would also swallow
    the real-chunk pixels that are the control. Sky = smooth (no luma step > SKY_MAX_GRAD
    inside a SKY_WIN window), blue-ish, connected to the top edge (or huge), outside the
    LOD mask. It is only used to keep the control ring on terrain and for the silhouette
    counts (LOD terrain where real shows sky and vice versa). Heavily fogged far terrain
    can pass as sky; LOD-mask metrics never depend on it.
  * Control ring = non-sky pixels RING_GAP_PX..RING_GAP_PX+RING_WIDTH_PX outside the LOD
    mask (real chunks next to the seam). They should be ~identical in both captures; if
    not, the captures differ (camera, time, fog) and the LOD numbers are suspect.
  * Filter-based metrics (DoG detail, SSIM) use normalised convolution inside each domain
    (LOD mask / everything else), so the seam edge itself never leaks into either side.
    Derivative metrics (Sobel edges, thin lines) skip pixels within EDGE_MARGIN_PX of the seam.
"""
from __future__ import annotations

import argparse
import base64
import html
import io
import json
import math
import os
import re
import sys
import time
import traceback
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont
from scipy import ndimage as ndi

# =============================================================================================
# thresholds / constants (0-255 units unless noted)
# =============================================================================================
# --- LOD mask from levels vs lod ---
LOD_DIFF_THRESH = 6            # max |levels - lod| over RGB to be a tint candidate
LOD_DIFF_THRESH_FALLBACK = 16  # same, when the tint model does not fit (diff-only mode)
TINT_MIX = 0.6                 # shader mix factor
TINT_S_RANGE = (0.30, 1.05)    # allowed scale s = 0.4 + 0.6*shade (with slack)
TINT_FIT_TOL = 0.06            # max per-channel error (0..1 units) of recovered tint vs LV[k]*s
TINT_FIT_MIN_SHARE = 0.5       # below this share of fitting candidates -> diff-only fallback
TINT_LOCAL_WIN = 15            # window (px) for the local tint-fit share
TINT_LOCAL_MIN_SHARE = 0.5     # a fitting px is LOD only if >= this share of changed px around it fit
LOD_MIN_BLOB_PX = 12           # drop mask components smaller than this (8-connected)
LOD_MAX_HOLE_PX = 4            # fill mask holes up to this many px (pin holes only)
LEVEL_SMOOTH_PX = 5            # majority-filter window for the per-pixel level map
LV = np.array([[1.0, 0.3, 0.3], [1.0, 0.7, 0.2], [1.0, 1.0, 0.3], [0.4, 1.0, 0.4]], np.float32)

# --- sky ---
SKY_MAX_GRAD = 3.0             # max luma step between neighbours inside the window
SKY_WIN = 5                    # smoothness window (px)
SKY_COLOR_GATE = True          # also require blue-ish colour
SKY_BLUE_TOL = 12              # blue-ish: B >= max(R, G) - tol
SKY_MIN_AREA_FRAC = 0.01       # smooth blobs not touching the top edge count only if this big
SKY_MAX_HOLE_PX = 400          # fill holes in the sky (stars, birds) up to this size
SKY_GROW_PX = 2                # extra dilation of sky when it is used as an exclusion

# --- regions ---
RING_GAP_PX = 4                # control ring starts this far outside the LOD mask
RING_WIDTH_PX = 12             # ... and is this wide
EDGE_MARGIN_PX = 4             # derivative metrics ignore pixels this close to the seam

# --- detail / edges / tiles ---
HF_FINE_SIGMA = 1.0            # fine DoG = Y - G(1)       (texels, grass blades, leaf holes)
HF_MED_SIGMA = 3.0             # medium DoG = G(1) - G(3)  (block-scale structure, plants)
EDGE_STRONG = 12.0             # Sobel gradient (luma per px) of a "strong" edge
THIN_SIGMA = 1.0               # thin vertical line detector scale (px)
THIN_THRESH = 6.0              # |d2Y/dx2| at THIN_SIGMA
THIN_ANISO = 2.0               # |Yxx| must exceed THIN_ANISO * |Yyy|
THIN_RIDGE_K = 0.5             # ridge, not step: |Yx| < K * sigma * |Yxx|
TILE = 16                      # tile size for tile correlation
TILE_MIN_PX = 64               # tile used if it has at least this many region px
TILE_MIN_STD = 2.0             # luma std below this = flat tile
SSIM_SIGMA = 1.5

# --- alignment check ---
ALIGN_MAX_SHIFT = 32           # px, phase-correlation search limit
PHASE_CROP = 1024              # centre crop used for phase correlation

# --- visuals ---
DE_HEAT_MAX = 30.0             # deltaE76 at the top of the colour scale
DE_HEAT_ALPHA_FULL = 8.0       # deltaE76 at which the heat colour is fully opaque
OUTSIDE_DIM = 0.4              # brightness factor outside the LOD mask in diff_heat
SIDE_MAX_W = 2400
GIF_MAX_W = 1600
GIF_FRAME_MS = 1000
DEBUG_MAX_W = 1600             # mask_levels.png width cap
CROP = 128
CROP_SCALE = 2
CROP_N = 8
CROP_STRIDE = 16
CROP_MIN_MASK_FRAC = 0.25      # crop windows must be at least this much LOD
CONTROL_WARN_DE = 2.0          # warn if the control ring mean deltaE76 exceeds this
CONTROL_WARN_LUMA = 2.0        # ... or |mean luma diff| exceeds this

# --- flicker ---
FLICKER_DIFF_THRESH = 20       # colour outside the neighbour's local colour box by more than this
FLICKER_LOCAL_SHIFT = 1        # +-px residual-motion tolerance (TAA-style neighbourhood box)
FLICKER_MAX_GLOBAL_SHIFT = 64  # px per frame, global camera motion search limit
FLICKER_REVERT_WINDOW = 4      # frames to look back/ahead for "returns to an earlier state"
FLICKER_MIN_BLOB_PX = 9
FLICKER_BLOB_CLOSE = 1         # closing iterations before blob labelling
FLICKER_TOP_BLOBS = 6
FLICKER_CROP_MAX_FRAMES = 8
FLICKER_CROP_CELL = 160
FLICKER_TRANSITION_SHARE = 0.2  # a blob "toggles at i" if this share of its px changed at i

IMG_EXT_REAL, IMG_EXT_LOD, IMG_EXT_LEVELS = "_real.png", "_lod.png", "_levels.png"


# =============================================================================================
# small helpers
# =============================================================================================
def natural_key(s):
    return [int(t) if t.isdigit() else t.lower() for t in re.split(r"(\d+)", str(s))]


def load_rgb(path) -> np.ndarray:
    with Image.open(path) as im:
        im.load()
        return np.array(im.convert("RGB"), dtype=np.uint8)  # alpha dropped, not composited


def crop_common(*imgs):
    h = min(i.shape[0] for i in imgs)
    w = min(i.shape[1] for i in imgs)
    return [i[:h, :w] for i in imgs]


def luma(img) -> np.ndarray:
    f = img.astype(np.float32)
    return 0.2126 * f[..., 0] + 0.7152 * f[..., 1] + 0.0722 * f[..., 2]


_c = np.arange(256, dtype=np.float64) / 255.0
_SRGB_LIN = np.where(_c <= 0.04045, _c / 12.92, ((_c + 0.055) / 1.055) ** 2.4).astype(np.float32)
_M_XYZ = np.array([[0.4124564, 0.3575761, 0.1804375],
                   [0.2126729, 0.7151522, 0.0721750],
                   [0.0193339, 0.1191920, 0.9503041]], np.float32)
_WHITE_D65 = np.array([0.95047, 1.0, 1.08883], np.float32)
_M_XYZN = (_M_XYZ / _WHITE_D65[:, None]).astype(np.float32)


def srgb_to_lab(img) -> np.ndarray:
    """uint8 sRGB (H,W,3) -> CIELAB D65 float32 (H,W,3)."""
    lin = _SRGB_LIN[img]
    xyz = lin @ _M_XYZN.T
    d = 6.0 / 29.0
    f = np.where(xyz > d ** 3, np.cbrt(np.maximum(xyz, 0)), xyz / (3 * d * d) + 4.0 / 29.0)
    lab = np.empty_like(xyz)
    lab[..., 0] = 116.0 * f[..., 1] - 16.0
    lab[..., 1] = 500.0 * (f[..., 0] - f[..., 1])
    lab[..., 2] = 200.0 * (f[..., 1] - f[..., 2])
    return lab


def rgb_hue(v):
    """hue in degrees of an (N,3) array (any positive scale)."""
    r, g, b = v[:, 0], v[:, 1], v[:, 2]
    mx = v.max(1)
    mn = v.min(1)
    d = np.maximum(mx - mn, 1e-9)
    h = np.where(mx == r, ((g - b) / d) % 6.0, np.where(mx == g, (b - r) / d + 2.0, (r - g) / d + 4.0))
    return h * 60.0


LV_HUE = rgb_hue(LV)


def remove_small(m, min_px):
    if min_px <= 1 or not m.any():
        return m
    lab, n = ndi.label(m, structure=np.ones((3, 3), bool))
    sizes = np.bincount(lab.ravel())
    keep = sizes >= min_px
    keep[0] = False
    return keep[lab]


def fill_small_holes(m, max_px):
    if max_px <= 0 or not m.any():
        return m
    lab, n = ndi.label(~m)
    if n == 0:
        return m
    sizes = np.bincount(lab.ravel())
    small = sizes <= max_px
    small[0] = False
    return m | small[lab]


def boundary(m, width=1):
    if not m.any():
        return m
    return m & ~ndi.binary_erosion(m, iterations=width, border_value=1)


def phase_shift(a, b, max_shift):
    """Integer (dy, dx) with a(p) ~= b(p - d), plus the normalised peak height."""
    H, W = a.shape
    ch, cw = min(H, PHASE_CROP), min(W, PHASE_CROP)
    y0, x0 = (H - ch) // 2, (W - cw) // 2
    A = a[y0:y0 + ch, x0:x0 + cw].astype(np.float64)
    B = b[y0:y0 + ch, x0:x0 + cw].astype(np.float64)
    win = np.outer(np.hanning(ch), np.hanning(cw))
    Fa = np.fft.rfft2((A - A.mean()) * win)
    Fb = np.fft.rfft2((B - B.mean()) * win)
    R = Fa * np.conj(Fb)
    R /= np.abs(R) + 1e-12
    r = np.fft.irfft2(R, s=(ch, cw))
    py, px = np.unravel_index(int(np.argmax(r)), r.shape)
    dy = py if py <= ch // 2 else py - ch
    dx = px if px <= cw // 2 else px - cw
    conf = float(r[py, px])
    if abs(dy) > max_shift or abs(dx) > max_shift:
        return (0, 0), conf
    return (int(dy), int(dx)), conf


def _f(x):
    return None if x is None else float(x)


def _ratio(a, b):
    if a is None or b is None or not math.isfinite(b) or abs(b) < 1e-9:
        return None
    return float(a) / float(b)


def jsonable(o):
    if isinstance(o, dict):
        return {str(k): jsonable(v) for k, v in o.items()}
    if isinstance(o, (list, tuple)):
        return [jsonable(v) for v in o]
    if isinstance(o, (bool, np.bool_)):
        return bool(o)
    if isinstance(o, (np.integer,)):
        return int(o)
    if isinstance(o, (float, np.floating)):
        f = float(o)
        if not math.isfinite(f):
            return None
        return float(f"{f:.6g}")
    if isinstance(o, np.ndarray):
        return jsonable(o.tolist())
    if isinstance(o, Path):
        return str(o)
    return o


def constants_dict():
    g = globals()
    return {k: (g[k].tolist() if isinstance(g[k], np.ndarray) else g[k]) for k in g
            if k.isupper() and not k.startswith("_") and not k.startswith("IMG_EXT")
            and isinstance(g[k], (int, float, tuple, bool, np.ndarray))}


def _font(size):
    try:
        return ImageFont.load_default(size=size)
    except Exception:
        return ImageFont.load_default()


def draw_label(draw, xy, text, font, fg=(255, 255, 255), bg=(0, 0, 0)):
    l, t, r, b = draw.textbbox(xy, text, font=font)
    draw.rectangle([l - 3, t - 2, r + 3, b + 2], fill=bg)
    draw.text(xy, text, fill=fg, font=font)


def to_img(a):
    return Image.fromarray(np.clip(a, 0, 255).astype(np.uint8))


def resize_rgb(arr_or_img, w, h, nearest=False):
    im = arr_or_img if isinstance(arr_or_img, Image.Image) else Image.fromarray(arr_or_img)
    if im.size == (w, h):
        return im.copy()
    return im.resize((w, h), Image.NEAREST if nearest else Image.LANCZOS)


def resize_mask(m, w, h):
    if m.shape[1] == w and m.shape[0] == h:
        return m.copy()
    im = Image.fromarray(m.astype(np.uint8) * 255).resize((w, h), Image.BILINEAR)
    return np.asarray(im) > 127


_HEAT_POS = np.array([0.0, 0.25, 0.5, 0.75, 1.0], np.float32)
_HEAT_RGB = np.array([[40, 60, 200], [0, 170, 230], [60, 205, 60], [250, 220, 0], [255, 40, 0]], np.float32)


def colormap(t):
    t = np.clip(np.asarray(t, np.float32), 0.0, 1.0)
    return np.stack([np.interp(t, _HEAT_POS, _HEAT_RGB[:, c]).astype(np.float32) for c in range(3)], -1)


def draw_colorbar(img, title, vmax, ticks, tick_fmt="{:g}"):
    """top-left (usually sky, so it rarely hides LOD terrain)."""
    d = ImageDraw.Draw(img)
    font = _font(14)
    x0, y0 = 14, 34
    bw = 256
    d.rectangle([x0 - 8, y0 - 28, x0 + bw + 60, y0 + 32], fill=(0, 0, 0))
    d.text((x0, y0 - 22), title, fill=(255, 255, 255), font=font)
    bar = colormap(np.linspace(0, 1, bw))[None].repeat(12, 0)
    img.paste(to_img(bar), (x0, y0))
    for v in ticks:
        x = x0 + int(round(min(v / vmax, 1.0) * (bw - 1)))
        d.line([x, y0 + 12, x, y0 + 16], fill=(255, 255, 255))
        d.text((x - 6, y0 + 17), tick_fmt.format(v), fill=(255, 255, 255), font=_font(11))


# =============================================================================================
# LOD mask + level map
# =============================================================================================
def build_lod_mask(lod, levels):
    H, W = lod.shape[:2]
    diff = np.abs(levels.astype(np.int16) - lod.astype(np.int16)).max(-1)
    cand = diff > LOD_DIFF_THRESH
    idx = np.flatnonzero(cand)
    n_cand = idx.size
    info = {"candidate_px": int(n_cand)}
    level_raw = np.full(H * W, -1, np.int8)
    raw = np.zeros(H * W, bool)
    share = 0.0
    if n_cand:
        c = lod.reshape(-1, 3)[idx].astype(np.float32) / 255.0
        t = levels.reshape(-1, 3)[idx].astype(np.float32) / 255.0
        v = (t - (1.0 - TINT_MIX) * c) / TINT_MIX          # recovered LV[k]*s
        errs = np.empty((n_cand, len(LV)), np.float32)
        for k, L in enumerate(LV):
            s = np.clip(v @ L / float(L @ L), *TINT_S_RANGE)
            errs[:, k] = np.abs(v - s[:, None] * L[None, :]).max(1)
        best = errs.argmin(1)
        err = errs[np.arange(n_cand), best]
        fit = err <= TINT_FIT_TOL
        share = float(fit.mean())
        info["tint_fit_share"] = share
        info["tint_fit_err_median"] = float(np.median(err[fit])) if fit.any() else None
    if n_cand and share >= TINT_FIT_MIN_SHARE:
        info["method"] = "tint_fit"
        # local purity: a fitting pixel counts only if most changed pixels around it fit too.
        # Single noisy pixels can fit by chance (grass ~ the LV3 direction + a small change);
        # a real LOD region fits ~everywhere. Local, so LOD next to animated water survives.
        fmap = np.zeros(H * W, np.float32)
        fmap[idx[fit]] = 1.0
        share_loc = (ndi.uniform_filter(fmap.reshape(H, W), TINT_LOCAL_WIN).ravel()[idx]
                     / np.maximum(ndi.uniform_filter(cand.astype(np.float32), TINT_LOCAL_WIN).ravel()[idx], 1e-6))
        del fmap
        keep = fit & (share_loc >= TINT_LOCAL_MIN_SHARE)
        raw[idx[keep]] = True
        level_raw[idx[keep]] = best[keep].astype(np.int8)
        info["rejected_candidates_px"] = int(n_cand - keep.sum())
        info["rejected_low_local_fit_px"] = int((fit & ~keep).sum())
    else:
        info["method"] = "diff_only" if n_cand else "empty"
        sel = np.flatnonzero(diff.ravel() > LOD_DIFF_THRESH_FALLBACK)
        raw[sel] = True
        if sel.size:
            c = lod.reshape(-1, 3)[sel].astype(np.float32) / 255.0
            t = levels.reshape(-1, 3)[sel].astype(np.float32) / 255.0
            v = np.clip((t - (1.0 - TINT_MIX) * c) / TINT_MIX, 0, None)
            h = rgb_hue(v)
            dh = np.abs(h[:, None] - LV_HUE[None, :])
            dh = np.minimum(dh, 360.0 - dh)
            level_raw[sel] = dh.argmin(1).astype(np.int8)
    raw = raw.reshape(H, W)
    level_raw = level_raw.reshape(H, W)
    info["raw_px"] = int(raw.sum())

    mask = remove_small(raw, LOD_MIN_BLOB_PX)
    mask = fill_small_holes(mask, LOD_MAX_HOLE_PX)
    info["removed_small_px"] = int((raw & ~mask).sum())
    info["filled_holes_px"] = int((mask & ~raw).sum())

    level = np.full((H, W), -1, np.int8)
    has = (level_raw >= 0) & mask
    if has.any():
        if (mask & ~has).any():
            iy, ix = ndi.distance_transform_edt(~has, return_distances=False, return_indices=True)
            filled = level_raw[iy, ix]
            del iy, ix
        else:
            filled = level_raw
        if LEVEL_SMOOTH_PX > 1:
            votes = np.stack([ndi.uniform_filter(((filled == k) & mask).astype(np.float32), LEVEL_SMOOTH_PX)
                              for k in range(len(LV))])
            smooth = votes.argmax(0).astype(np.int8)
            del votes
        else:
            smooth = filled
        level[mask] = smooth[mask]
        info["level_agrees_with_raw"] = float((level[has] == level_raw[has]).mean())
    n_mask = int(mask.sum())
    info["level_px"] = {f"L{k}": int((level == k).sum()) for k in range(len(LV))}
    info["level_frac_of_mask"] = {f"L{k}": (int((level == k).sum()) / n_mask if n_mask else None)
                                  for k in range(len(LV))}
    return mask, level, info


# =============================================================================================
# sky
# =============================================================================================
def detect_sky(img, Y, exclude=None):
    """Smooth, blue-ish, top-connected (or huge) region. Returns the sky mask grown back to the
    silhouette by the smoothness-window radius (not beyond)."""
    H, W = Y.shape
    g = np.zeros_like(Y)
    gx = np.abs(np.diff(Y, axis=1))
    gy = np.abs(np.diff(Y, axis=0))
    g[:, :-1] = gx
    g[:, 1:] = np.maximum(g[:, 1:], gx)
    g[:-1] = np.maximum(g[:-1], gy)
    g[1:] = np.maximum(g[1:], gy)
    cand = ndi.maximum_filter(g, size=SKY_WIN) <= SKY_MAX_GRAD
    if SKY_COLOR_GATE:
        r = img[..., 0].astype(np.int16)
        gg = img[..., 1].astype(np.int16)
        b = img[..., 2].astype(np.int16)
        cand &= b >= np.maximum(r, gg) - SKY_BLUE_TOL
    if exclude is not None:
        cand &= ~exclude
    lab, n = ndi.label(cand)
    if n == 0:
        return cand
    sizes = np.bincount(lab.ravel())
    keep = sizes >= SKY_MIN_AREA_FRAC * H * W
    keep[np.unique(lab[0])] = True
    keep[0] = False
    sky = keep[lab]
    sky = fill_small_holes(sky, SKY_MAX_HOLE_PX)
    if sky.any() and SKY_WIN // 2 > 0:
        sky = ndi.binary_dilation(sky, iterations=SKY_WIN // 2)
    if exclude is not None:
        sky &= ~exclude
    return sky


# =============================================================================================
# per-pair maps and region metrics
# =============================================================================================
def domain_maps(Yr, Yl, doms):
    """DoG detail maps and SSIM using normalised convolution inside each domain."""
    gf = ndi.gaussian_filter
    out = {k: np.zeros_like(Yr) for k in ("fine_r", "fine_l", "med_r", "med_l", "ssim")}
    C1, C2 = (0.01 * 255) ** 2, (0.03 * 255) ** 2
    for m in doms:
        if not m.any():
            continue
        mf = m.astype(np.float32)
        d1 = np.maximum(gf(mf, HF_FINE_SIGMA), 1e-6)
        d2 = np.maximum(gf(mf, HF_MED_SIGMA), 1e-6)
        ds = np.maximum(gf(mf, SSIM_SIGMA), 1e-6)
        for Y, fk, mk in ((Yr, "fine_r", "med_r"), (Yl, "fine_l", "med_l")):
            Ym = Y * mf
            b1 = gf(Ym, HF_FINE_SIGMA) / d1
            b2 = gf(Ym, HF_MED_SIGMA) / d2
            out[fk][m] = (Y - b1)[m]
            out[mk][m] = (b1 - b2)[m]
        mx = gf(Yr * mf, SSIM_SIGMA) / ds
        my = gf(Yl * mf, SSIM_SIGMA) / ds
        sxx = gf(Yr * Yr * mf, SSIM_SIGMA) / ds - mx * mx
        syy = gf(Yl * Yl * mf, SSIM_SIGMA) / ds - my * my
        sxy = gf(Yr * Yl * mf, SSIM_SIGMA) / ds - mx * my
        s = ((2 * mx * my + C1) * (2 * sxy + C2)) / ((mx * mx + my * my + C1) * (sxx + syy + C2))
        out["ssim"][m] = s[m]
    return out


def sobel_mag(Y):
    gx = ndi.sobel(Y, axis=1) / 8.0
    gy = ndi.sobel(Y, axis=0) / 8.0
    return np.hypot(gx, gy)


def thin_vertical(Y):
    Lxx = ndi.gaussian_filter(Y, THIN_SIGMA, order=(0, 2), truncate=3.0)
    Lyy = ndi.gaussian_filter(Y, THIN_SIGMA, order=(2, 0), truncate=3.0)
    Lx = ndi.gaussian_filter(Y, THIN_SIGMA, order=(0, 1), truncate=3.0)
    a = np.abs(Lxx)
    return (a > THIN_THRESH) & (a > THIN_ANISO * np.abs(Lyy)) & (np.abs(Lx) < THIN_RIDGE_K * THIN_SIGMA * a)


def _tiles(a, th, tw):
    return a[:th * TILE, :tw * TILE].reshape(th, TILE, tw, TILE).swapaxes(1, 2).reshape(th * tw, TILE * TILE)


def tile_metrics(R, ctx):
    H, W = R.shape
    th, tw = H // TILE, W // TILE
    res = {"n": 0}
    if th == 0 or tw == 0:
        return res
    w = _tiles(R, th, tw)
    n = w.sum(1)
    sel = n >= TILE_MIN_PX
    if not sel.any():
        return res
    w = w[sel].astype(np.float32)
    n = n[sel].astype(np.float32)
    yr = _tiles(ctx["Yr"], th, tw)[sel]
    yl = _tiles(ctx["Yl"], th, tw)[sel]
    mr = (yr * w).sum(1) / n
    ml = (yl * w).sum(1) / n
    dr = yr - mr[:, None]
    dl = yl - ml[:, None]
    vr = (dr * dr * w).sum(1) / n
    vl = (dl * dl * w).sum(1) / n
    cv = (dr * dl * w).sum(1) / n
    sr, sl = np.sqrt(vr), np.sqrt(vl)
    both = (sr >= TILE_MIN_STD) & (sl >= TILE_MIN_STD)
    corr = cv[both] / (sr[both] * sl[both])
    fr = _tiles(ctx["fine_r"], th, tw)[sel]
    fl = _tiles(ctx["fine_l"], th, tw)[sel]
    er = (fr * fr * w).sum(1) / n
    el = (fl * fl * w).sum(1) / n
    okE = er > 0.25
    lr = np.log2((el[okE] + 1e-3) / er[okE])
    tmc = None
    if mr.size > 2 and mr.std() > 1e-6 and ml.std() > 1e-6:
        tmc = float(np.corrcoef(mr, ml)[0, 1])
    res.update({
        "n": int(sel.sum()),
        "n_textured": int(both.sum()),
        "corr_mean": _f(corr.mean()) if corr.size else None,
        "corr_median": _f(np.median(corr)) if corr.size else None,
        "corr_below_0_5_frac": _f((corr < 0.5).mean()) if corr.size else None,
        "flat_in_lod_frac": _f(((sl < TILE_MIN_STD) & (sr >= TILE_MIN_STD)).mean()),
        "hf_fine_log2_ratio_median": _f(np.median(lr)) if lr.size else None,
        "hf_fine_lost_frac": _f((lr < -1.0).mean()) if lr.size else None,
        "tile_mean_corr": tmc,
    })
    return res


def region_metrics(R, ctx):
    n = int(R.sum())
    H, W = R.shape
    res = {"px": n, "frac_of_image": n / float(H * W)}
    if n == 0:
        return res
    yr = ctx["Yr"][R]
    yl = ctx["Yl"][R]
    d = yl - yr
    res["brightness"] = {
        "luma_real_mean": _f(yr.mean()), "luma_lod_mean": _f(yl.mean()),
        "diff_mean": _f(d.mean()), "diff_median": _f(np.median(d)),
        "diff_p05": _f(np.percentile(d, 5)), "diff_p95": _f(np.percentile(d, 95)),
        "ratio": _ratio(yl.mean(), yr.mean()),
    }
    lr = ctx["lab_r"][R]
    ll = ctx["lab_l"][R]
    dlab = ll - lr
    dC = np.hypot(ll[:, 1], ll[:, 2]) - np.hypot(lr[:, 1], lr[:, 2])
    de = ctx["dE"][R]
    res["colour"] = {
        "dL_mean": _f(dlab[:, 0].mean()), "da_mean": _f(dlab[:, 1].mean()), "db_mean": _f(dlab[:, 2].mean()),
        "dC_mean": _f(dC.mean()),
        "dE76_mean": _f(de.mean()), "dE76_median": _f(np.median(de)), "dE76_p95": _f(np.percentile(de, 95)),
    }
    fr, fl = ctx["fine_r"][R], ctx["fine_l"][R]
    mr, ml = ctx["med_r"][R], ctx["med_l"][R]
    efr, efl, emr, eml = (float((x * x).mean()) for x in (fr, fl, mr, ml))
    res["detail"] = {
        "hf_fine_energy_real": efr, "hf_fine_energy_lod": efl, "hf_fine_ratio": _ratio(efl, efr),
        "hf_med_energy_real": emr, "hf_med_energy_lod": eml, "hf_med_ratio": _ratio(eml, emr),
    }
    Re = R & ctx["edge_ok"]
    note = None
    if Re.sum() < max(50, 0.05 * n):
        Re, note = R, "region too thin for the seam margin; edges counted on all region px"
    ne = int(Re.sum())
    er_, el_ = ctx["edge_r"][Re].mean(), ctx["edge_l"][Re].mean()
    tr_, tl_ = ctx["thin_r"][Re].mean(), ctx["thin_l"][Re].mean()
    res["edges"] = {
        "px": ne,
        "strong_edge_frac_real": _f(er_), "strong_edge_frac_lod": _f(el_), "strong_edge_ratio": _ratio(el_, er_),
        "thin_vert_frac_real": _f(tr_), "thin_vert_frac_lod": _f(tl_), "thin_vert_ratio": _ratio(tl_, tr_),
    }
    if note:
        res["edges"]["note"] = note
    res["tiles"] = tile_metrics(R, ctx)
    res["ssim_mean"] = _f(ctx["ssim"][R].mean())
    return res


def top_windows(score, mask, n, size, stride, min_mask_frac):
    H, W = score.shape
    size = min(size, H, W)
    ii = np.zeros((H + 1, W + 1), np.float64)
    ii[1:, 1:] = score.astype(np.float64).cumsum(0).cumsum(1)
    im = np.zeros((H + 1, W + 1), np.float64)
    im[1:, 1:] = mask.astype(np.float64).cumsum(0).cumsum(1)
    ys = np.unique(np.r_[np.arange(0, H - size + 1, stride), H - size])
    xs = np.unique(np.r_[np.arange(0, W - size + 1, stride), W - size])
    Y0, X0 = np.meshgrid(ys, xs, indexing="ij")
    Y0, X0 = Y0.ravel(), X0.ravel()

    def box(I):
        return (I[Y0 + size, X0 + size] - I[Y0, X0 + size] - I[Y0 + size, X0] + I[Y0, X0]) / float(size * size)

    s, f = box(ii), box(im)
    order = np.argsort(-s, kind="stable")
    chosen = []
    for min_f in (min_mask_frac, 1e-9, -1.0):
        for i in order:
            if f[i] < min_f and min_f > 0:
                continue
            y, x = int(Y0[i]), int(X0[i])
            if any(abs(y - cy) < size and abs(x - cx) < size for cy, cx, _, _ in chosen):
                continue
            chosen.append((y, x, float(s[i]), float(f[i])))
            if len(chosen) >= n:
                break
        if len(chosen) >= n or min_f < 0:
            break
    return [{"x": x, "y": y, "w": size, "h": size, "mean_dE76": sc, "mask_frac": fr} for y, x, sc, fr in chosen]


# =============================================================================================
# pair rendering
# =============================================================================================
def render_heat(lod, dE, mask):
    g = (luma(lod) * 0.55)[..., None]
    a = (np.clip(dE / DE_HEAT_ALPHA_FULL, 0, 1) * 0.85)[..., None]
    out = g * (1 - a) + colormap(dE / DE_HEAT_MAX) * a
    out[~mask] *= OUTSIDE_DIM
    b = boundary(mask)
    out[b] = out[b] * 0.4 + 0.6 * 255.0
    img = to_img(out)
    draw_colorbar(img, "deltaE76 lod vs real (outside LOD mask dimmed)", DE_HEAT_MAX,
                  [0, 5, 10, 20, 30])
    return img


def render_side_by_side(real, lod, heat_img, mask, path):
    H, W = real.shape[:2]
    gap, lab_h = 6, 26
    pw = min(W, (SIDE_MAX_W - 2 * gap) // 3)
    ph = max(1, round(H * pw / W))
    ob = boundary(resize_mask(mask, pw, ph))
    panels = []
    for src in (real, lod):
        p = np.array(resize_rgb(src, pw, ph))
        p[ob] = (255, 0, 255)
        panels.append(Image.fromarray(p))
    panels.append(resize_rgb(heat_img, pw, ph))
    canvas = Image.new("RGB", (3 * pw + 2 * gap, ph + lab_h), (24, 24, 24))
    d = ImageDraw.Draw(canvas)
    font = _font(16)
    for i, (p, t) in enumerate(zip(panels, ("REAL (large rd, LOD off)", "LOD (small rd, LOD on)",
                                            "deltaE76 heat"))):
        canvas.paste(p, (i * (pw + gap), lab_h))
        d.text((i * (pw + gap) + 6, 4), t, fill=(235, 235, 235), font=font)
    canvas.save(path)


def save_gif(path, frames, ms):
    combo = Image.fromarray(np.concatenate(frames, axis=0))
    pal = combo.quantize(colors=256, method=Image.Quantize.FASTOCTREE)
    ims = [Image.fromarray(f).quantize(palette=pal, dither=Image.Dither.NONE) for f in frames]
    ims[0].save(path, save_all=True, append_images=ims[1:], duration=ms, loop=0)


def render_gif(real, lod, mask, path):
    H, W = real.shape[:2]
    w = min(W, GIF_MAX_W)
    h = max(1, round(H * w / W))
    ob = boundary(resize_mask(mask, w, h))
    frames = []
    font = _font(22)
    for src, t in ((real, "REAL"), (lod, "LOD")):
        p = np.array(resize_rgb(src, w, h))
        p[ob] = (255, 0, 255)
        im = Image.fromarray(p)
        draw_label(ImageDraw.Draw(im), (10, 8), t, font)
        frames.append(np.array(im))
    save_gif(path, frames, GIF_FRAME_MS)


def render_crops(real, lod, heat, tops, level, path):
    cell = CROP * CROP_SCALE
    gap, hdr, cols = 4, 22, 2
    pair_w = 3 * cell + 2 * gap
    n = max(1, len(tops))
    rows = math.ceil(n / cols)
    Wc = cols * pair_w + (cols - 1) * 16 + 16
    Hc = rows * (cell + hdr + 10) + 8
    canvas = Image.new("RGB", (Wc, Hc), (28, 28, 28))
    d = ImageDraw.Draw(canvas)
    font = _font(14)
    small = _font(12)
    heat_a = np.asarray(heat)
    if not tops:
        d.text((10, 10), "no regions", fill=(255, 255, 255), font=font)
    for i, t in enumerate(tops):
        x0 = 8 + (i % cols) * (pair_w + 16)
        y0 = 8 + (i // cols) * (cell + hdr + 10)
        x, y, w, h = t["x"], t["y"], t["w"], t["h"]
        lv = level[y:y + h, x:x + w]
        lv = lv[lv >= 0]
        lvs = f"L{int(np.bincount(lv).argmax())}" if lv.size else "-"
        d.text((x0, y0 + 2), f"#{i + 1}  x={x} y={y}  mean dE={t['mean_dE76']:.1f}  LOD {t['mask_frac']:.0%} {lvs}",
               fill=(240, 240, 240), font=font)
        for j, (src, lab) in enumerate(((real, "real"), (lod, "lod"), (heat_a, "dE"))):
            c = Image.fromarray(np.ascontiguousarray(src[y:y + h, x:x + w])).resize(
                (w * CROP_SCALE, h * CROP_SCALE), Image.NEAREST)
            px = x0 + j * (cell + gap)
            canvas.paste(c, (px, y0 + hdr))
            draw_label(d, (px + 4, y0 + hdr + 3), lab, small)
    canvas.save(path)


def render_mask_levels(lod, mask, level, ring, sky_l, sky_r, path):
    g = (luma(lod) * 0.45)[..., None].repeat(3, -1)
    out = g.copy()
    for k in range(len(LV)):
        s = level == k
        out[s] = 0.35 * g[s] + 0.65 * LV[k] * 255.0
    out[ring] = 0.4 * g[ring] + 0.6 * np.array([0, 255, 255], np.float32)
    out[sky_l] = 0.5 * g[sky_l] + 0.5 * np.array([70, 110, 255], np.float32)
    sil_a = mask & sky_r          # LOD terrain where real shows sky
    sil_b = sky_l & ~sky_r        # sky in lod where real shows terrain
    out[sil_a] = (255, 0, 255)
    out[sil_b] = (255, 255, 255)
    H, W = lod.shape[:2]
    w = min(W, DEBUG_MAX_W)
    h = max(1, round(H * w / W))
    im = resize_rgb(to_img(out), w, h)
    d = ImageDraw.Draw(im)
    font = _font(14)
    items = [(f"L{k}", tuple(int(c) for c in LV[k] * 255)) for k in range(len(LV))] + [
        ("control ring", (0, 255, 255)), ("sky (lod)", (70, 110, 255)),
        ("LOD over real sky", (255, 0, 255)), ("lod sky, real terrain", (255, 255, 255))]
    x = 10
    for t, col in items:
        d.rectangle([x, 10, x + 14, 24], fill=col)
        l, tp, r, b = d.textbbox((x + 18, 9), t, font=font)
        d.rectangle([l - 2, tp - 2, r + 2, b + 2], fill=(0, 0, 0))
        d.text((x + 18, 9), t, fill=(255, 255, 255), font=font)
        x = r + 14
    im.save(path)


# =============================================================================================
# pair
# =============================================================================================
def run_pair(src_dir, name, out_dir=None, align=False, verbose=True):
    t0 = time.time()
    src_dir = Path(src_dir)
    paths = {"real": src_dir / f"{name}{IMG_EXT_REAL}", "lod": src_dir / f"{name}{IMG_EXT_LOD}",
             "levels": src_dir / f"{name}{IMG_EXT_LEVELS}"}
    missing = [str(p) for p in paths.values() if not p.is_file()]
    if missing:
        raise FileNotFoundError("missing input(s): " + ", ".join(missing))
    out_dir = Path(out_dir) if out_dir else src_dir / f"seam_{name}"
    out_dir.mkdir(parents=True, exist_ok=True)
    warnings = []

    real, lod, levels = (load_rgb(paths[k]) for k in ("real", "lod", "levels"))
    sizes = {k: [int(a.shape[1]), int(a.shape[0])] for k, a in zip(("real", "lod", "levels"), (real, lod, levels))}
    if len({tuple(v) for v in sizes.values()}) > 1:
        warnings.append(f"image sizes differ {sizes}; cropped to the common top-left area")
    real, lod, levels = crop_common(real, lod, levels)

    Yr, Yl = luma(real), luma(lod)
    shift, conf = phase_shift(Yl, Yr, ALIGN_MAX_SHIFT)     # lod(p) ~= real(p - d)
    applied = False
    if shift != (0, 0):
        if align:
            H0, W0 = real.shape[:2]
            dy, dx = shift
            real = np.roll(real, shift, axis=(0, 1))
            y0, y1 = max(0, dy), H0 + min(0, dy)
            x0, x1 = max(0, dx), W0 + min(0, dx)
            real, lod, levels = (a[y0:y1, x0:x1] for a in (real, lod, levels))
            Yr, Yl = luma(real), luma(lod)
            applied = True
            warnings.append(f"real was shifted by dx={dx} dy={dy} px to match lod (--align); borders cropped")
        else:
            warnings.append(f"real vs lod look shifted by dx={shift[1]} dy={shift[0]} px "
                            f"(phase peak {conf:.2f}); recapture or rerun with --align")
    H, W = real.shape[:2]

    mask, level, mask_info = build_lod_mask(lod, levels)
    if mask_info["method"] == "diff_only":
        warnings.append("levels-vs-lod change does not fit the tint model; mask from a plain diff "
                        f"threshold ({LOD_DIFF_THRESH_FALLBACK}), levels from nearest hue")
    if not mask.any():
        warnings.append("no LOD pixels found (levels == lod everywhere)")

    sky_l = detect_sky(lod, Yl, exclude=mask)
    sky_r = detect_sky(real, Yr)
    sky_l_x = ndi.binary_dilation(sky_l, iterations=SKY_GROW_PX) if sky_l.any() else sky_l
    sky_r_x = ndi.binary_dilation(sky_r, iterations=SKY_GROW_PX) if sky_r.any() else sky_r

    if mask.any():
        dist_out = ndi.distance_transform_edt(~mask).astype(np.float32)
        dist_in = ndi.distance_transform_edt(mask).astype(np.float32)
    else:
        dist_out = np.full((H, W), np.inf, np.float32)
        dist_in = np.zeros((H, W), np.float32)
    ring = (dist_out > RING_GAP_PX) & (dist_out <= RING_GAP_PX + RING_WIDTH_PX) & ~sky_l_x & ~sky_r_x
    edge_ok = (mask & (dist_in > EDGE_MARGIN_PX)) | (~mask & (dist_out > EDGE_MARGIN_PX))
    del dist_in, dist_out

    lab_r, lab_l = srgb_to_lab(real), srgb_to_lab(lod)
    dE = np.sqrt(((lab_l - lab_r) ** 2).sum(-1))
    doms = [mask, ~mask] if mask.any() else [np.ones((H, W), bool)]
    ctx = {"Yr": Yr, "Yl": Yl, "lab_r": lab_r, "lab_l": lab_l, "dE": dE, "edge_ok": edge_ok}
    ctx.update(domain_maps(Yr, Yl, doms))
    ctx["edge_r"] = sobel_mag(Yr) > EDGE_STRONG
    ctx["edge_l"] = sobel_mag(Yl) > EDGE_STRONG
    ctx["thin_r"] = thin_vertical(Yr)
    ctx["thin_l"] = thin_vertical(Yl)

    regions = {"lod": region_metrics(mask, ctx)}
    for k in range(len(LV)):
        Rk = level == k
        if Rk.any():
            regions[f"L{k}"] = region_metrics(Rk, ctx)
    regions["control_ring"] = region_metrics(ring, ctx)

    ident = (real == lod).all(-1)
    sky_info = {
        "method": "smooth + blue-ish + top-connected, outside LOD mask (see docstring)",
        "sky_lod_frac": float(sky_l.mean()), "sky_real_frac": float(sky_r.mean()),
        "sky_identical_frac": float(ident[sky_l].mean()) if sky_l.any() else None,
        "sky_lod_mean_dE76": float(dE[sky_l].mean()) if sky_l.any() else None,
    }
    sil_a = mask & sky_r
    sil_b = sky_l & ~sky_r_x
    silhouette = {
        "lod_terrain_where_real_sky_px": int(sil_a.sum()),
        "lod_terrain_where_real_sky_frac_of_mask": (float(sil_a.sum()) / mask.sum()) if mask.any() else None,
        "lod_sky_where_real_terrain_px": int(sil_b.sum()),
        "lod_sky_where_real_terrain_frac_of_image": float(sil_b.mean()),
    }

    ring_m = regions["control_ring"]
    if ring_m["px"]:
        rde = ring_m["colour"]["dE76_mean"]
        rdl = ring_m["brightness"]["diff_mean"]
        if rde > CONTROL_WARN_DE or abs(rdl) > CONTROL_WARN_LUMA:
            warnings.append(f"control ring is not ~identical (mean dE76 {rde:.2f}, mean dLuma {rdl:+.2f}): "
                            "captures differ outside the LOD (camera, time, fog, entities) - LOD numbers suspect")
    elif mask.any():
        warnings.append("control ring is empty (no non-sky real-chunk pixels next to the LOD mask)")

    tops = top_windows(dE, mask, CROP_N, CROP, CROP_STRIDE, CROP_MIN_MASK_FRAC)

    # ---- outputs ----
    heat = render_heat(lod, dE, mask)
    heat.save(out_dir / "diff_heat.png")
    render_side_by_side(real, lod, heat, mask, out_dir / "side_by_side.png")
    render_gif(real, lod, mask, out_dir / "flicker.gif")
    render_crops(real, lod, heat, tops, level, out_dir / "crops.png")
    render_mask_levels(lod, mask, level, ring, sky_l, sky_r, out_dir / "mask_levels.png")

    metrics = {
        "name": name,
        "inputs": {k: str(v) for k, v in paths.items()},
        "input_sizes": sizes,
        "size": [W, H],
        "alignment": {"shift_px": {"dx": shift[1], "dy": shift[0]}, "phase_peak": conf, "applied": applied},
        "mask": dict(mask_info, lod_px=int(mask.sum()), lod_frac=float(mask.mean())),
        "sky": sky_info,
        "silhouette": silhouette,
        "regions": regions,
        "top_regions": tops,
        "warnings": warnings,
        "outputs": {k: str(out_dir / k) for k in ("metrics.json", "diff_heat.png", "side_by_side.png",
                                                    "flicker.gif", "crops.png", "mask_levels.png")},
        "constants": constants_dict(),
        "seconds": time.time() - t0,
    }
    metrics = jsonable(metrics)
    (out_dir / "metrics.json").write_text(json.dumps(metrics, indent=2), encoding="utf-8")
    if verbose:
        print_pair_summary(metrics)
    return metrics


def _fmt(v, nd=2, pct=False, sign=False):
    if v is None:
        return "-"
    if pct:
        return f"{100 * v:.{nd}f}%"
    return f"{v:+.{nd}f}" if sign else f"{v:.{nd}f}"


def _g(d, *keys):
    for k in keys:
        if not isinstance(d, dict) or k not in d:
            return None
        d = d[k]
    return d


def print_pair_summary(m):
    mk = m["mask"]
    lv = "  ".join(f"{k} {_fmt(v, 1, pct=True)}" for k, v in mk["level_frac_of_mask"].items() if v)
    print(f"[pair] {m['name']}: {m['size'][0]}x{m['size'][1]}  LOD mask {_fmt(mk['lod_frac'], 1, pct=True)} "
          f"({mk['method']}, tint fit {_fmt(mk.get('tint_fit_share'), 1, pct=True)})  {lv}")
    hdr = (f"  {'region':<13}{'px%':>7}{'dLuma':>8}{'med':>7}{'dL*':>7}{'da*':>7}{'db*':>7}{'dE76':>7}"
           f"{'HFfine':>8}{'HFmed':>7}{'edges':>7}{'thinV':>7}{'tCorr':>7}{'SSIM':>7}")
    print(hdr)
    for rn, r in m["regions"].items():
        if not r["px"]:
            print(f"  {rn:<13}{'0':>7}")
            continue
        print(f"  {rn:<13}{_fmt(r['frac_of_image'], 1, pct=True):>7}"
              f"{_fmt(_g(r, 'brightness', 'diff_mean'), 1, sign=True):>8}"
              f"{_fmt(_g(r, 'brightness', 'diff_median'), 1, sign=True):>7}"
              f"{_fmt(_g(r, 'colour', 'dL_mean'), 1, sign=True):>7}"
              f"{_fmt(_g(r, 'colour', 'da_mean'), 1, sign=True):>7}"
              f"{_fmt(_g(r, 'colour', 'db_mean'), 1, sign=True):>7}"
              f"{_fmt(_g(r, 'colour', 'dE76_mean'), 2):>7}"
              f"{_fmt(_g(r, 'detail', 'hf_fine_ratio'), 2):>8}"
              f"{_fmt(_g(r, 'detail', 'hf_med_ratio'), 2):>7}"
              f"{_fmt(_g(r, 'edges', 'strong_edge_ratio'), 2):>7}"
              f"{_fmt(_g(r, 'edges', 'thin_vert_ratio'), 2):>7}"
              f"{_fmt(_g(r, 'tiles', 'corr_median'), 2):>7}"
              f"{_fmt(r.get('ssim_mean'), 3):>7}")
    s = m["silhouette"]
    print(f"  silhouette: LOD over real sky {s['lod_terrain_where_real_sky_px']} px, "
          f"lod sky over real terrain {s['lod_sky_where_real_terrain_px']} px;  "
          f"align shift dx={m['alignment']['shift_px']['dx']} dy={m['alignment']['shift_px']['dy']}")
    for w in m["warnings"]:
        print("  WARNING:", w)
    print(f"  -> {Path(m['outputs']['metrics.json']).parent}  ({m['seconds']:.1f} s)")


# =============================================================================================
# flicker
# =============================================================================================
class _FrameCache:
    """Aligned frames + their local colour boxes, loaded lazily, evicted as the window slides."""

    def __init__(self, files, shifts, H, W):
        self.files, self.shifts, self.H, self.W = files, shifts, H, W
        self.cache = {}

    def aligned(self, i):
        img = load_rgb(self.files[i])[:self.H, :self.W]
        dy, dx = self.shifts[i]
        return np.roll(img, (-dy, -dx), axis=(0, 1)) if (dy or dx) else img

    def get(self, i):
        if i not in self.cache:
            a = self.aligned(i)
            k = 2 * FLICKER_LOCAL_SHIFT + 1
            lo = ndi.minimum_filter(a, size=(k, k, 1))
            hi = ndi.maximum_filter(a, size=(k, k, 1))
            self.cache[i] = (a.reshape(-1, 3), lo.reshape(-1, 3), hi.reshape(-1, 3))
        return self.cache[i]

    def evict_below(self, i):
        for k in [k for k in self.cache if k < i]:
            del self.cache[k]


def _box_dist(a, lo, hi):
    a16 = a.astype(np.int16)
    d = np.maximum(lo.astype(np.int16) - a16, a16 - hi.astype(np.int16)).max(-1)
    return np.maximum(d, 0)


def _sym_dist(fi, fj, idx=None):
    ai, loi, hii = fi
    aj, loj, hij = fj
    if idx is not None:
        ai, loi, hii, aj, loj, hij = (x[idx] for x in (ai, loi, hii, aj, loj, hij))
    return np.maximum(_box_dist(ai, loj, hij), _box_dist(aj, loi, hii))


def run_flicker(frames_dir, out_dir=None, pattern="frame*.png", verbose=True):
    t0 = time.time()
    frames_dir = Path(frames_dir)
    files = sorted((p for p in frames_dir.glob(pattern) if p.is_file()), key=lambda p: natural_key(p.name))
    if not files and pattern != "*.png":
        files = sorted((p for p in frames_dir.glob("*.png") if p.is_file()), key=lambda p: natural_key(p.name))
    if len(files) < 2:
        raise FileNotFoundError(f"need at least 2 frames in {frames_dir} (pattern {pattern})")
    out_dir = Path(out_dir) if out_dir else frames_dir / "flicker_out"
    out_dir.mkdir(parents=True, exist_ok=True)
    N = len(files)
    warnings = []

    # pass 1: sizes + global motion from consecutive frames
    sizes = []
    prevY = None
    deltas = [(0, 0)]
    confs = []
    with Image.open(files[0]) as im0:
        H, W = im0.size[1], im0.size[0]
    for f in files:
        with Image.open(f) as im:
            sizes.append(im.size)
            H, W = min(H, im.size[1]), min(W, im.size[0])
    if len(set(sizes)) > 1:
        warnings.append(f"frame sizes differ; cropped to {W}x{H}")
    for i, f in enumerate(files):
        Y = luma(load_rgb(f)[:H, :W])
        if prevY is not None:
            d, c = phase_shift(Y, prevY, FLICKER_MAX_GLOBAL_SHIFT)   # f_i(p) ~= f_{i-1}(p - d)
            deltas.append(d)
            confs.append(c)
        prevY = Y
    del prevY
    # f_i(p) = f_0(p - S_i) with S_i = sum(d)  =>  aligned_i(p) = f_i(p + S_i) = f_0(p)
    shifts = []
    acc = np.zeros(2, int)
    for d in deltas:
        acc = acc + np.array(d)
        shifts.append((int(acc[0]), int(acc[1])))
    valid = np.ones((H, W), bool)
    for dy, dx in shifts:
        v = np.zeros((H, W), bool)
        v[max(0, -dy):H - max(0, dy), max(0, -dx):W - max(0, dx)] = True
        valid &= v
    valid = ndi.binary_erosion(valid, iterations=FLICKER_LOCAL_SHIFT + 1, border_value=0)
    if not valid.any():
        raise RuntimeError("camera moved too much: no pixel is visible in every frame")
    vflat = valid.ravel()

    # pass 2: unexplained changes, reverting toggles
    cache = _FrameCache(files, shifts, H, W)
    P = H * W
    n_change = np.zeros(P, np.uint16)
    n_revert = np.zeros(P, np.uint16)
    trans_idx = {}
    per_trans = []
    RW = FLICKER_REVERT_WINDOW
    for i in range(1, N):
        cache.evict_below(max(0, i - 1 - RW))
        fi, fp = cache.get(i), cache.get(i - 1)
        ch = (_sym_dist(fi, fp) > FLICKER_DIFF_THRESH) & vflat
        idx = np.flatnonzero(ch)
        trans_idx[i] = idx
        per_trans.append(idx.size / float(valid.sum()))
        if idx.size == 0:
            continue
        tog = np.zeros(idx.size, bool)
        for j in range(i + 1, min(N, i + RW + 1)):          # returns to the pre-change state later
            tog |= _sym_dist(cache.get(j), fp, idx) <= FLICKER_DIFF_THRESH
        for k in range(max(0, i - 1 - RW), i - 1):          # new state equals an earlier one
            tog |= _sym_dist(fi, cache.get(k), idx) <= FLICKER_DIFF_THRESH
        n_change[idx] += 1
        n_revert[idx[tog]] += 1
    cache.cache.clear()
    n_change = n_change.reshape(H, W)
    n_revert = n_revert.reshape(H, W)

    # blobs
    m = n_change > 0
    if FLICKER_BLOB_CLOSE > 0 and m.any():
        m = ndi.binary_closing(m, iterations=FLICKER_BLOB_CLOSE) | m
    m = remove_small(m & valid, FLICKER_MIN_BLOB_PX)
    lab, nb = ndi.label(m, structure=np.ones((3, 3), bool))
    blobs = []
    if nb:
        objs = ndi.find_objects(lab)
        labflat = lab.ravel()
        area = np.bincount(labflat, minlength=nb + 1)
        tog_sum = np.bincount(labflat, weights=n_change.ravel().astype(np.float64), minlength=nb + 1)
        rev_px = np.bincount(labflat, weights=(n_revert.ravel() > 0).astype(np.float64), minlength=nb + 1)
        chg_px = np.bincount(labflat, weights=(n_change.ravel() > 0).astype(np.float64), minlength=nb + 1)
        tr_counts = {i: np.bincount(labflat[idx], minlength=nb + 1) for i, idx in trans_idx.items() if idx.size}
        for b in range(1, nb + 1):
            sl = objs[b - 1]
            if sl is None:
                continue
            trans = [i for i, cnt in tr_counts.items() if cnt[b] >= max(1, FLICKER_TRANSITION_SHARE * chg_px[b])]
            blobs.append({
                "label": b,
                "bbox": [int(sl[1].start), int(sl[0].start), int(sl[1].stop), int(sl[0].stop)],
                "area_px": int(area[b]),
                "toggle_sum": int(tog_sum[b]),
                "max_toggles": int(n_change[sl][lab[sl] == b].max()),
                "reverting_share": float(rev_px[b] / chg_px[b]) if chg_px[b] else 0.0,
                "transitions": sorted(trans),
            })
        blobs.sort(key=lambda d: (-d["toggle_sum"], -d["area_px"]))
    largest = max(blobs, key=lambda d: d["area_px"]) if blobs else None

    # outputs
    base = cache.aligned(0)
    render_flicker_heat(base, n_change, valid, blobs[:FLICKER_TOP_BLOBS], out_dir / "flicker_heat.png")
    render_flicker_crops(cache, N, blobs[:FLICKER_TOP_BLOBS], out_dir / "flicker_crops.png")

    nv = float(valid.sum())
    changed_px = int(((n_change > 0) & valid).sum())
    metrics = {
        "frames": [str(f) for f in files],
        "n_frames": N,
        "size": [W, H],
        "coords": "frame 0 pixel coordinates (later frames aligned onto frame 0 by integer global shift)",
        "global_shift_px": [{"dx": s[1], "dy": s[0]} for s in shifts],
        "global_shift_meaning": "image content displacement of each frame relative to frame 0",
        "phase_peak": confs,
        "valid_px": int(nv),
        "toggle_px_frac": changed_px / nv,
        "reverting_px_frac": float(((n_revert > 0) & valid).sum()) / nv,
        "mean_toggles_per_toggling_px": float(n_change[n_change > 0].mean()) if changed_px else 0.0,
        "max_toggles": int(n_change.max()),
        "per_transition_changed_frac": per_trans,
        "n_blobs": len(blobs),
        "largest_blob": largest,
        "blobs": blobs[:50],
        "warnings": warnings,
        "outputs": {k: str(out_dir / k) for k in ("metrics.json", "flicker_heat.png", "flicker_crops.png")},
        "constants": constants_dict(),
        "seconds": time.time() - t0,
    }
    metrics = jsonable(metrics)
    (out_dir / "metrics.json").write_text(json.dumps(metrics, indent=2), encoding="utf-8")
    if verbose:
        print(f"[flicker] {frames_dir}: {N} frames {W}x{H}, toggling px {_fmt(metrics['toggle_px_frac'], 3, pct=True)} "
              f"(reverting {_fmt(metrics['reverting_px_frac'], 3, pct=True)}), blobs {len(blobs)}, "
              f"max toggles/px {metrics['max_toggles']}")
        gs = [(d["dx"], d["dy"]) for d in metrics["global_shift_px"]]
        print(f"  global shift per frame (dx,dy): {gs}")
        for k, b in enumerate(blobs[:FLICKER_TOP_BLOBS]):
            print(f"  #{k + 1} bbox(x0,y0,x1,y1)={b['bbox']} area={b['area_px']} max_toggles={b['max_toggles']} "
                  f"reverting={b['reverting_share']:.0%} transitions={b['transitions']}")
        for w in warnings:
            print("  WARNING:", w)
        print(f"  -> {out_dir}  ({metrics['seconds']:.1f} s)")
    return metrics


def render_flicker_heat(base, count, valid, blobs, path):
    g = (luma(base) * 0.5)[..., None].repeat(3, -1)
    g[~valid] *= 0.4
    mx = max(int(count.max()), 1)
    sel = count > 0
    if sel.any():
        t = (count[sel].astype(np.float32) - 1) / max(mx - 1, 1) * 0.75 + 0.25
        g[sel] = 0.1 * g[sel] + 0.9 * colormap(t)
    img = to_img(g)
    d = ImageDraw.Draw(img)
    font = _font(16)
    for k, b in enumerate(blobs):
        x0, y0, x1, y1 = b["bbox"]
        p = 6
        d.rectangle([x0 - p, y0 - p, x1 + p, y1 + p], outline=(255, 255, 255), width=2)
        draw_label(d, (x0 - p, max(0, y0 - p - 20)), f"#{k + 1}", font)
    draw_colorbar(img, f"toggles per pixel (1..{mx})", 1.0, [0.25, 1.0], tick_fmt="")
    dd = ImageDraw.Draw(img)
    dd.text((14 + int(0.25 * 255) - 4, 51), "1", fill=(255, 255, 255), font=_font(11))
    dd.text((14 + 255 - 8, 51), str(mx), fill=(255, 255, 255), font=_font(11))
    img.save(path)


def render_flicker_crops(cache, N, blobs, path):
    cell, hdr, gap = FLICKER_CROP_CELL, 22, 6
    font, small = _font(14), _font(12)
    if not blobs:
        im = Image.new("RGB", (480, 60), (28, 28, 28))
        ImageDraw.Draw(im).text((10, 20), "no toggling regions found", fill=(255, 255, 255), font=font)
        im.save(path)
        return
    H, W = cache.H, cache.W
    plans = []
    need = set()
    for b in blobs:
        x0, y0, x1, y1 = b["bbox"]
        bw, bh = x1 - x0, y1 - y0
        side = max(64, int(max(bw, bh) * 1.6) + 16)
        cx, cy = (x0 + x1) // 2, (y0 + y1) // 2
        cx0 = int(np.clip(cx - side // 2, 0, max(0, W - side)))
        cy0 = int(np.clip(cy - side // 2, 0, max(0, H - side)))
        cw, chh = min(side, W), min(side, H)
        fr = sorted({i - 1 for i in b["transitions"]} | set(b["transitions"]))
        if not fr:
            fr = list(range(min(N, FLICKER_CROP_MAX_FRAMES)))
        fr = fr[:FLICKER_CROP_MAX_FRAMES]
        plans.append((b, (cx0, cy0, cw, chh), fr))
        need.update(fr)
    crops = {}
    for i in sorted(need):
        a = cache.aligned(i)
        for k, (b, (cx0, cy0, cw, chh), fr) in enumerate(plans):
            if i in fr:
                crops[(k, i)] = a[cy0:cy0 + chh, cx0:cx0 + cw].copy()
    ncol = max(len(p[2]) for p in plans)
    Wc = 10 + ncol * (cell + gap)
    Hc = 10 + len(plans) * (cell + hdr + 12)
    canvas = Image.new("RGB", (Wc, Hc), (28, 28, 28))
    d = ImageDraw.Draw(canvas)
    for k, (b, (cx0, cy0, cw, chh), fr) in enumerate(plans):
        y = 10 + k * (cell + hdr + 12)
        d.text((10, y), f"#{k + 1} bbox={b['bbox']} area={b['area_px']}px toggles={b['max_toggles']} "
                        f"reverting={b['reverting_share']:.0%}  (red = changed vs previous frame)",
               fill=(240, 240, 240), font=font)
        sc = cell / float(max(cw, chh))
        for j, i in enumerate(fr):
            c = Image.fromarray(crops[(k, i)])
            c = c.resize((max(1, round(cw * sc)), max(1, round(chh * sc))), Image.NEAREST if sc >= 1 else Image.LANCZOS)
            x = 10 + j * (cell + gap)
            canvas.paste(c, (x, y + hdr))
            if i in b["transitions"]:
                d.rectangle([x - 2, y + hdr - 2, x + c.width + 1, y + hdr + c.height + 1], outline=(255, 40, 40), width=3)
            draw_label(d, (x + 4, y + hdr + 3), f"f{i:02d}", small)
    canvas.save(path)


# =============================================================================================
# report
# =============================================================================================
def _img_src(png_path: Path, html_dir: Path, link: bool, jpeg_q=88, max_w=None):
    if link:
        try:
            return os.path.relpath(png_path, html_dir).replace("\\", "/")
        except ValueError:
            pass
    with Image.open(png_path) as im:
        im = im.convert("RGB")
        if max_w and im.width > max_w:
            im = im.resize((max_w, round(im.height * max_w / im.width)), Image.LANCZOS)
        buf = io.BytesIO()
        im.save(buf, "JPEG", quality=jpeg_q)
    return "data:image/jpeg;base64," + base64.b64encode(buf.getvalue()).decode("ascii")


def _href(p: Path, html_dir: Path):
    try:
        return os.path.relpath(p, html_dir).replace("\\", "/")
    except ValueError:
        return Path(p).resolve().as_uri()


_REPORT_COLS = [
    ("px % img", ("frac_of_image",), 1, "pct"),
    ("dLuma mean", ("brightness", "diff_mean"), 1, "sign"),
    ("dLuma med", ("brightness", "diff_median"), 1, "sign"),
    ("luma ratio", ("brightness", "ratio"), 3, ""),
    ("dL*", ("colour", "dL_mean"), 1, "sign"),
    ("da*", ("colour", "da_mean"), 1, "sign"),
    ("db*", ("colour", "db_mean"), 1, "sign"),
    ("dC*", ("colour", "dC_mean"), 1, "sign"),
    ("dE76 mean", ("colour", "dE76_mean"), 2, ""),
    ("dE76 p95", ("colour", "dE76_p95"), 1, ""),
    ("HF fine", ("detail", "hf_fine_ratio"), 2, ""),
    ("HF med", ("detail", "hf_med_ratio"), 2, ""),
    ("edges", ("edges", "strong_edge_ratio"), 2, ""),
    ("thin vert", ("edges", "thin_vert_ratio"), 2, ""),
    ("tile corr", ("tiles", "corr_median"), 2, ""),
    ("flat tiles", ("tiles", "flat_in_lod_frac"), 1, "pct"),
    ("SSIM", ("ssim_mean",), 3, ""),
]


def _cell(r, keys, nd, kind):
    v = _g(r, *keys)
    if kind == "pct":
        return _fmt(v, nd, pct=True)
    return _fmt(v, nd, sign=(kind == "sign"))


def write_report(src_dir: Path, results, out_html: Path, link: bool):
    hd = out_html.parent
    e = html.escape
    parts = ["<!doctype html><html><head><meta charset='utf-8'><title>EH seam report</title><style>",
             "body{font:14px/1.45 Segoe UI,system-ui,sans-serif;margin:16px;color:#1d1d1d;background:#fff}",
             "h1{font-size:22px;margin:0 0 6px}h2{font-size:18px;margin:28px 0 6px;border-top:2px solid #ddd;padding-top:12px}",
             "table{border-collapse:collapse;margin:6px 0 10px;font-variant-numeric:tabular-nums}",
             "th,td{border:1px solid #ccc;padding:3px 7px;text-align:right;white-space:nowrap}",
             "th{background:#f0f0f0}td:first-child,th:first-child{text-align:left}",
             "tr.ring td{background:#f4f8ff}td.bad{background:#ffd9d9}.warn{color:#a33}",
             "img{max-width:100%;height:auto;border:1px solid #bbb;display:block;margin:6px 0}",
             ".muted{color:#666}details{margin:8px 0}code{background:#f3f3f3;padding:0 3px}",
             "</style></head><body>",
             f"<h1>Extreme Horizons seam report</h1><p class='muted'>{e(str(src_dir))} &middot; "
             f"{time.strftime('%Y-%m-%d %H:%M:%S')} &middot; {len(results)} viewpoint(s)</p>",
             "<details><summary>what the columns mean</summary><ul>"
             "<li>all differences are <b>lod - real</b>, ratios are <b>lod / real</b> (1 = same, &lt;1 = LOD has less)</li>"
             "<li><b>dLuma</b>: Rec.709 luma on 0-255 sRGB values; <b>dL* da* db* dC*</b>: CIELAB D65 mean differences "
             "(dC* &lt; 0 = LOD less saturated); <b>dE76</b>: per-pixel CIELAB distance</li>"
             "<li><b>HF fine</b>: energy ratio of Y - G(1px) (texels, grass, leaf holes); <b>HF med</b>: G(1) - G(3) "
             "(block-scale structure, plants)</li>"
             "<li><b>edges</b>: share of strong Sobel edges; <b>thin vert</b>: share of thin vertical ridges (grass blades, "
             "stems, trunks)</li>"
             "<li><b>tile corr</b>: median luma correlation real vs lod per 16x16 tile (textured tiles); "
             "<b>flat tiles</b>: tiles textured in real but flat in lod; <b>SSIM</b>: mean SSIM (sigma 1.5)</li>"
             "<li><b>control ring</b>: real-chunk pixels just outside the LOD mask; should be ~0 / ~1. "
             f"Red cells: ring dE76 &gt; {CONTROL_WARN_DE} or |ring dLuma| &gt; {CONTROL_WARN_LUMA}.</li></ul></details>"]

    # summary
    parts.append("<h2 style='border:0;margin-top:12px'>Summary (LOD region)</h2><table><tr><th>viewpoint</th>"
                 "<th>method</th>" + "".join(f"<th>{e(c[0])}</th>" for c in _REPORT_COLS) +
                 "<th>ring dE76</th><th>ring dLuma</th><th>warnings</th></tr>")
    for name, m, err in results:
        if m is None:
            parts.append(f"<tr><td>{e(name)}</td><td colspan='{len(_REPORT_COLS) + 4}' class='bad'>"
                         f"failed: {e(err or '')}</td></tr>")
            continue
        r = m["regions"]["lod"]
        ring = m["regions"]["control_ring"]
        rde = _g(ring, "colour", "dE76_mean")
        rdl = _g(ring, "brightness", "diff_mean")
        bad_de = rde is not None and rde > CONTROL_WARN_DE
        bad_dl = rdl is not None and abs(rdl) > CONTROL_WARN_LUMA
        parts.append(f"<tr><td><a href='#{e(name)}'>{e(name)}</a></td><td>{e(m['mask']['method'])}</td>" +
                     "".join(f"<td>{_cell(r, k, nd, kind)}</td>" for _, k, nd, kind in _REPORT_COLS) +
                     f"<td class='{'bad' if bad_de else ''}'>{_fmt(rde, 2)}</td>"
                     f"<td class='{'bad' if bad_dl else ''}'>{_fmt(rdl, 2, sign=True)}</td>"
                     f"<td>{len(m['warnings'])}</td></tr>")
    parts.append("</table>")

    for name, m, err in results:
        parts.append(f"<h2 id='{e(name)}'>{e(name)}</h2>")
        if m is None:
            parts.append(f"<p class='warn'>failed: {e(err or '')}</p>")
            continue
        od = Path(m["outputs"]["metrics.json"]).parent
        mk = m["mask"]
        lv = ", ".join(f"{k} {_fmt(v, 1, pct=True)}" for k, v in mk["level_frac_of_mask"].items() if v)
        sil = m["silhouette"]
        parts.append(f"<p>{m['size'][0]}x{m['size'][1]} &middot; LOD mask {_fmt(mk['lod_frac'], 1, pct=True)} of image "
                     f"({e(mk['method'])}, tint fit {_fmt(mk.get('tint_fit_share'), 1, pct=True)}) &middot; levels: {e(lv)}"
                     f" &middot; LOD over real sky {sil['lod_terrain_where_real_sky_px']} px &middot; "
                     f"lod sky over real terrain {sil['lod_sky_where_real_terrain_px']} px</p>")
        for w in m["warnings"]:
            parts.append(f"<p class='warn'>&#9888; {e(w)}</p>")
        parts.append("<table><tr><th>region</th>" + "".join(f"<th>{e(c[0])}</th>" for c in _REPORT_COLS) + "</tr>")
        for rn, r in m["regions"].items():
            label = {"lod": "LOD (all)", "control_ring": "control ring"}.get(rn, rn)
            cls = " class='ring'" if rn == "control_ring" else ""
            if not r["px"]:
                parts.append(f"<tr{cls}><td>{e(label)}</td><td colspan='{len(_REPORT_COLS)}'>empty</td></tr>")
                continue
            parts.append(f"<tr{cls}><td>{e(label)}</td>" +
                         "".join(f"<td>{_cell(r, k, nd, kind)}</td>" for _, k, nd, kind in _REPORT_COLS) + "</tr>")
        parts.append("</table>")
        links = " &middot; ".join(f"<a href='{e(_href(od / f, hd))}'>{e(f)}</a>" for f in
                                  ("side_by_side.png", "diff_heat.png", "crops.png", "flicker.gif",
                                   "mask_levels.png", "metrics.json"))
        parts.append(f"<p class='muted'>{links}</p>")
        parts.append(f"<p class='muted'>real | lod | deltaE heat (magenta = LOD mask outline)</p>"
                     f"<a href='{e(_href(od / 'side_by_side.png', hd))}'>"
                     f"<img src='{_img_src(od / 'side_by_side.png', hd, link, 85)}' alt='side by side'></a>")
        parts.append(f"<p class='muted'>8 most different 128px regions (real | lod | dE), 2x nearest</p>"
                     f"<a href='{e(_href(od / 'crops.png', hd))}'>"
                     f"<img src='{_img_src(od / 'crops.png', hd, link, 92)}' alt='crops'></a>")
    parts.append("</body></html>")
    out_html.parent.mkdir(parents=True, exist_ok=True)
    out_html.write_text("\n".join(parts), encoding="utf-8")


def run_report(src_dir, out_html=None, link=False, align=False):
    src_dir = Path(src_dir)
    names = sorted({p.name[:-len(IMG_EXT_REAL)] for p in src_dir.glob(f"*{IMG_EXT_REAL}")}, key=natural_key)
    complete = [n for n in names if (src_dir / f"{n}{IMG_EXT_LOD}").is_file()
                and (src_dir / f"{n}{IMG_EXT_LEVELS}").is_file()]
    skipped = [n for n in names if n not in complete]
    if skipped:
        print(f"[report] skipping incomplete viewpoint(s): {', '.join(skipped)}")
    if not complete:
        raise FileNotFoundError(f"no complete <name>_real/_lod/_levels.png triplets in {src_dir}")
    results = []
    for n in complete:
        try:
            results.append((n, run_pair(src_dir, n, align=align), None))
        except Exception as ex:  # keep going, show the failure in the report
            traceback.print_exc()
            results.append((n, None, f"{type(ex).__name__}: {ex}"))
    out_html = Path(out_html) if out_html else src_dir / "seam_report.html"
    write_report(src_dir, results, out_html, link)
    print(f"[report] {len(results)} viewpoint(s) -> {out_html}")
    return out_html


# =============================================================================================
def main(argv=None):
    ap = argparse.ArgumentParser(description="Extreme Horizons LOD seam comparison",
                                 formatter_class=argparse.RawDescriptionHelpFormatter, epilog=__doc__)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("pair", help="compare <name>_real/_lod/_levels.png")
    p.add_argument("dir")
    p.add_argument("name")
    p.add_argument("--out", help="output dir (default <dir>/seam_<name>/)")
    p.add_argument("--align", action="store_true", help="shift real onto lod if they look offset")
    p = sub.add_parser("flicker", help="find toggling regions in consecutive frames")
    p.add_argument("dir")
    p.add_argument("--out", help="output dir (default <dir>/flicker_out/)")
    p.add_argument("--glob", default="frame*.png", help="frame file pattern (default frame*.png, falls back to *.png)")
    p = sub.add_parser("report", help="run pair for every complete triplet and write one HTML")
    p.add_argument("dir")
    p.add_argument("--out", help="html path (default <dir>/seam_report.html)")
    p.add_argument("--link", action="store_true", help="reference PNGs by relative path instead of embedding")
    p.add_argument("--align", action="store_true")
    a = ap.parse_args(argv)
    try:
        if a.cmd == "pair":
            run_pair(a.dir, a.name, a.out, align=a.align)
        elif a.cmd == "flicker":
            run_flicker(a.dir, a.out, pattern=a.glob)
        else:
            run_report(a.dir, a.out, link=a.link, align=a.align)
    except FileNotFoundError as ex:
        print(f"error: {ex}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
