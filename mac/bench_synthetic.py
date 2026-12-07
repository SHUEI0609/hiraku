"""Synthetic orbit benchmark: realistic-ish phone photos of known solids.

Not a substitute for real photos. It reproduces the conditions the old
pipeline ignored: perspective camera, downward tilt, azimuth error from the
rotation sensor, off-centre framing, distance changes, table/wall background,
shadow and JPEG noise. Scores are measured on held-out orthographic views.

  python3 bench_synthetic.py --server DIR --out result.json [--samples DIR]
  python3 bench_synthetic.py --compare old.json new.json
"""
import argparse
import base64
import io
import json
import sys
import time

import cv2
import numpy as np
from PIL import Image
from scipy.spatial import cKDTree
from skimage.measure import marching_cubes


def occupancy(name, n=96):
    g = np.linspace(-.6, .6, n)
    y = np.linspace(-.02, 1.02, n)
    X, Y, Z = np.meshgrid(g, y, g, indexing="ij")
    r = np.hypot(X, Z)
    inside_h = (Y >= 0) & (Y <= 1)
    if name == "box":
        occ = inside_h & (abs(X) <= .4) & (abs(Z) <= .25)
    elif name == "frustum":  # flower pot: narrower at the base
        occ = inside_h & (r <= .24+.12*Y)
    elif name == "prism":  # triangular prism standing on a triangle
        corners = np.array([[-.4, -.25], [.4, -.25], [0., .45]])
        occ = inside_h.copy()
        for (x0, z0), (x1, z1) in zip(corners, np.roll(corners, -1, 0)):
            occ &= (x1-x0)*(Z-z0) - (z1-z0)*(X-x0) >= 0
    elif name == "square":
        occ = inside_h & (abs(X) <= .35) & (abs(Z) <= .35)
    elif name == "cylinder":
        occ = inside_h & (r <= .3)
    elif name == "cone":
        occ = inside_h & (r <= .4*(1-Y))
    elif name == "bottle":
        radius = np.where(Y < .55, .28, np.where(Y < .72, .28-(Y-.55)/.17*.17, .11))
        occ = inside_h & (r <= radius)
    elif name == "mug":
        body = (Y >= 0) & (Y <= .8) & (r <= .3)
        ring = np.hypot(np.hypot(X-.42, Y-.4)-.15, Z) <= .045
        occ = body | (ring & (X > .28))
    elif name == "step":
        occ = (abs(Z) <= .25) & (abs(X) <= .4) & (Y >= 0) & ((Y <= .5) | ((Y <= 1) & (X <= 0)))
    else:
        raise ValueError(name)
    verts, faces, _, _ = marching_cubes(np.pad(occ, 1).astype(np.float32), .5)
    verts = (verts-1)*[g[1]-g[0], y[1]-y[0], g[1]-g[0]]+[g[0], y[0], g[0]]
    return verts, faces


def camera(azimuth, elevation, distance, target):
    c = target + distance*np.array([-np.sin(azimuth)*np.cos(elevation), np.sin(elevation),
                                    np.cos(azimuth)*np.cos(elevation)])
    f = target - c
    f /= np.linalg.norm(f)
    right = np.cross(f, [0, 1, 0])
    right /= np.linalg.norm(right)
    up = np.cross(right, f)
    return c, f, right, up


def render(verts, faces, azimuth, elevation, distance, target, rng, size=(480, 640)):
    w, h = size
    focal = (w/2)/np.tan(np.deg2rad(25))
    c, f, right, up = camera(azimuth, elevation, distance, target)
    def proj(p):
        d = p-c
        z = d@f
        return np.stack((w/2+focal*(d@right)/z, h/2-focal*(d@up)/z), -1), z
    # Background: tabletop below its far edge, wall above.
    edge = proj(np.array([[target[0], 0, target[2]]]) + 1.4*np.array([f[0], 0, f[2]])/np.hypot(f[0], f[2]))[0][0, 1]
    rows = np.arange(h)[:, None, None]
    wall = np.array([224, 222, 216.])
    table = np.array([186, 156, 118.]) * (0.9+0.1*rows/h)
    img = np.where(rows > edge, table, wall) * np.ones((h, w, 3))
    # Soft contact shadow under the base.
    base = verts[verts[:, 1] < .03]
    if len(base):
        centre = base.mean(0)
        pts, _ = proj(centre+(base-centre)*1.25+[.05, 0, .03])
        shadow = np.zeros((h, w), np.float32)
        cv2.fillConvexPoly(shadow, cv2.convexHull(pts.astype(np.int32)), 1.)
        shadow = cv2.GaussianBlur(shadow, (0, 0), 6)
        img *= (1-.25*shadow)[..., None]
    pts, z = proj(verts)
    tri = pts[faces]
    normals = np.cross(verts[faces[:, 1]]-verts[faces[:, 0]], verts[faces[:, 2]]-verts[faces[:, 0]])
    normals /= np.linalg.norm(normals, axis=1, keepdims=True)+1e-12
    light = -f+up*.8-right*.5
    light /= np.linalg.norm(light)
    shade = .35+.65*abs(normals@light)  # marching-cubes winding is not guaranteed outward
    color = np.array([62, 84, 150.])
    for i in np.argsort(-z[faces].mean(1)):
        cv2.fillConvexPoly(img, np.rint(tri[i]*4).astype(np.int32), (color*shade[i]).tolist(),
                           lineType=cv2.LINE_AA, shift=2)
    img += rng.normal(0, 3, img.shape)
    out = io.BytesIO()
    Image.fromarray(np.clip(img, 0, 255).astype(np.uint8)).save(out, "JPEG", quality=85)
    return base64.b64encode(out.getvalue()).decode()


def sweep(name, seed, slots=12, distance=1.9, wobble=0., tilts=None):
    """wobble: per-photo elevation spread in degrees. tilts: list to fill with each camera's pitch (degrees down)."""
    rng = np.random.default_rng(seed)
    verts, faces = occupancy(name)
    elevation = np.deg2rad(rng.uniform(12, 28))
    frames = []
    for i in range(slots):
        azimuth = 2*np.pi*i/slots + np.deg2rad(rng.normal(0, 7))
        target = np.array([0, .5, 0]) + rng.uniform(-.07, .07, 3)
        tilt = elevation + np.deg2rad(rng.normal(0, wobble)) if wobble else elevation
        frames.append(render(verts, faces, azimuth, tilt, distance*rng.uniform(.93, 1.07), target, rng))
        if tilts is not None:
            _, forward, _, _ = camera(azimuth, tilt, 1., target)
            tilts.append(float(np.rad2deg(np.arcsin(-forward[1]))))
    return verts, faces, frames, np.rad2deg(elevation)


def normalise(verts):
    v = np.asarray(verts, float)
    lo, hi = v.min(0), v.max(0)
    return (v-(lo+hi)/2)/(hi[1]-lo[1])


def silhouettes(verts, faces, n=200):
    out = []
    for elevation in (0, np.deg2rad(30)):
        for k in range(12):
            a = np.deg2rad(15+30*k)
            u = verts[:, 0]*np.cos(a)+verts[:, 2]*np.sin(a)
            t = verts[:, 0]*np.sin(a)-verts[:, 2]*np.cos(a)
            v = verts[:, 1]*np.cos(elevation)+t*np.sin(elevation)
            px = np.stack(((u/1.8+.5)*n, (.5-v/1.8)*n), -1)
            img = np.zeros((n, n), np.uint8)
            cv2.fillPoly(img, list(np.rint(px[faces]*4).astype(np.int32)), 1, shift=2)
            out.append(img > 0)
    return out


def score(gt, mesh):
    gv, rv = normalise(gt[0]), normalise(mesh["vertices"])
    rf = np.asarray(mesh["faces"])
    a, b = silhouettes(gv, gt[1]), silhouettes(rv, rf)
    iou = np.mean([(x & y).sum()/max(1, (x | y).sum()) for x, y in zip(a, b)])
    chamfer = (cKDTree(rv).query(gv)[0].mean()+cKDTree(gv).query(rv)[0].mean())/2
    return float(iou), float(chamfer)


SHAPES = ("box", "cylinder", "cone", "bottle", "mug", "step")


def run(server_dir, out, seeds, samples):
    sys.path.insert(0, server_dir)
    from server import infer_orbit
    rows = []
    for name in SHAPES:
        for seed in seeds:
            verts, faces, frames, elevation = sweep(name, seed)
            if samples and seed == seeds[0]:
                Image.open(io.BytesIO(base64.b64decode(frames[1]))).save(f"{samples}/{name}_view1.jpg")
            start = time.time()
            try:
                result = infer_orbit(frames, with_mesh=True)
                iou, chamfer = score((verts, faces), result["mesh"])
                row = dict(shape=name, seed=seed, iou=iou, chamfer=chamfer, kind=result["kind"],
                           faces=len(result["mesh"]["faces"]))
            except ValueError as exc:
                row = dict(shape=name, seed=seed, iou=0., chamfer=None, kind=None, faces=0, error=str(exc))
            row.update(seconds=round(time.time()-start, 2), elevation=round(elevation, 1))
            rows.append(row)
            print(json.dumps(row, ensure_ascii=False), flush=True)
    json.dump(rows, open(out, "w"), ensure_ascii=False, indent=1)


def compare(old, new):
    old, new = json.load(open(old)), json.load(open(new))
    print("| 形状 | 旧 IoU | 新 IoU | 旧 Chamfer | 新 Chamfer | 旧 失敗 | 新 失敗 | 新 秒 |")
    print("|---|---|---|---|---|---|---|---|")
    for name in SHAPES:
        o = [r for r in old if r["shape"] == name]
        n = [r for r in new if r["shape"] == name]
        def m(rows, key):
            vals = [r[key] for r in rows if r.get(key) is not None and "error" not in r]
            return f"{np.mean(vals):.3f}" if vals else "-"
        fails = lambda rows: sum("error" in r for r in rows)
        print(f"| {name} | {m(o,'iou')} | {m(n,'iou')} | {m(o,'chamfer')} | {m(n,'chamfer')} | "
              f"{fails(o)}/{len(o)} | {fails(n)}/{len(n)} | {m(n,'seconds')} |")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--server")
    p.add_argument("--out")
    p.add_argument("--seeds", type=int, default=3)
    p.add_argument("--samples")
    p.add_argument("--compare", nargs=2)
    a = p.parse_args()
    if a.compare:
        compare(*a.compare)
    else:
        run(a.server, a.out, list(range(a.seeds)), a.samples)
