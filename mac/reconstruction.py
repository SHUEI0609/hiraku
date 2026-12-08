"""Visual hull from an orbit sweep, self-calibrating every view.

The phone's slot angle, framing and distance are only approximate, and it is
held above the object looking down from close range. Each view is a pinhole
camera aimed at the object: an azimuth refined around its slot angle, a
per-view image offset and distance, and one shared downward tilt. The focal
length is a typical phone main camera. Masks stay full-frame so every view
shares one pixel scale instead of each silhouette being stretched to its own
height. World unit: the nominal camera distance.
"""
import numpy as np
import cv2
from scipy import ndimage
from skimage.measure import marching_cubes

ELEVATIONS = np.deg2rad(np.arange(0, 31, 6))  # the app asks for a near-level camera
COARSE_STEPS = np.deg2rad(np.arange(-20, 21, 5))
FINE_STEPS = np.deg2rad([-2.5, -1.25, 1.25, 2.5])
SCALES = (.94, .97, 1.03, 1.06)
MAX_DRIFT = np.deg2rad(20)
MIN_SCORE = .6
ROUGH_AGREE = .75  # when no voxel is inside every outline: keep those inside 3/4 of them (a few bad masks)
PENALTY = .004  # IoU per degree away from the sensor angle
# shortcut: phone renderer cost is unknown; raise after measuring on the Redmi 12 5G.
MAX_FACES = 8000
CONE_TAPER = .2         # top/bottom radius below this: a cone
CYLINDER_TAPER = .165   # |log(top/bottom radius)| below this: a cylinder (measured: cylinders <=.14, frustums >=.18)
LINEAR = .9             # radius profile this straight (R^2) to call it a frustum
PRISM_MARGIN = .02      # a triangular prism must match the photos clearly better than a box
STRAIGHT = .82  # outline share in long straight edges: boxes measured .87-.95, round solids .38-.76
# Focal length / long image side for ~26 mm-equivalent phone main cameras.
# shortcut: assumes no digital zoom or heavy crop; read EXIF FocalLengthIn35mmFilm if the app keeps it.
FOCAL = .78
NEAR = .05  # closer than this to the lens (in camera distances) cannot be the object


class View:
    def __init__(self, angle, mask):
        self.mask, self.slot = mask, angle
        self.h, self.w = mask.shape
        self.focal = FOCAL*max(self.h, self.w)/self.h  # in image heights
        rows, cols = np.nonzero(mask)
        self.centroid = np.array([cols.mean(), rows.mean()])/self.h
        self.size = np.array([np.ptp(cols)+1, np.ptp(rows)+1])/self.h
        self.box_centre = np.array([cols.min()+cols.max(), rows.min()+rows.max()])/(2*self.h)
        self.lowres = {}
        self.phi = None
        self.reset()

    def reset(self):
        self.theta, self.scale, self.offset, self.score = self.slot, 1., self.box_centre.copy(), 1.

    def project(self, phi, x, y, z, theta, scale):
        """Image position (column, row) relative to the offset, in image heights, and whether it is in front."""
        a = x*np.cos(theta) + z*np.sin(theta)
        t = x*np.sin(theta) - z*np.cos(theta)  # horizontal, away from the camera
        phi = phi if self.phi is None else self.phi  # the phone's own tilt, when it sent one
        depth = 1/scale + t*np.cos(phi) - y*np.sin(phi)
        k = self.focal/np.maximum(depth, NEAR)
        return k*a, -k*(y*np.cos(phi) + t*np.sin(phi)), depth > NEAR

    def low(self, f):
        if f not in self.lowres:
            m = cv2.resize(self.mask.astype(np.float32), None, fx=f/self.h, fy=f/self.h, interpolation=cv2.INTER_AREA)
            self.lowres[f] = m > .5
        return self.lowres[f]


def make_grid(views, phi, n):
    if views[0].phi is not None:  # the phones' own tilts
        phi = float(np.median([v.phi for v in views]))
    half_w = .65*max(v.size[0]/(v.scale*v.focal) for v in views)
    half_h = .65*max(v.size[1]/(v.scale*v.focal) for v in views)/np.cos(phi)
    step = 2*max(half_w, half_h)/n
    return np.arange(-half_w, half_w+step/2, step), np.arange(-half_h, half_h+step/2, step), step


def carve(views, phi, xs, ys):
    X, Y, Z = np.meshgrid(xs, ys, xs, indexing="ij", sparse=True)
    out = []
    for v in views:
        du, dv, front = v.project(phi, X, Y, Z, v.theta, v.scale)
        ci = np.rint((v.offset[0] + du)*v.h).astype(int)
        ri = np.rint((v.offset[1] + dv)*v.h).astype(int)
        inside = (ci >= 0) & (ci < v.w) & (ri >= 0) & (ri < v.h)
        sample = v.mask[np.clip(ri, 0, v.h-1), np.clip(ci, 0, v.w-1)]
        out.append((front & (sample | ~inside), inside & sample))  # outside the frame says nothing
    votes, seen = map(np.stack, zip(*out))
    # ...but a close-up leaves space above the object outside every frame: keep only what most views saw.
    return votes & (seen.sum(0) >= max(2, len(views)/2))


def overlap(big, small, oy, ox):
    H, W = big.shape
    h, w = small.shape
    y0, y1, x0, x1 = max(0, oy), min(H, oy+h), max(0, ox), min(W, ox+w)
    inter = (big[y0:y1, x0:x1] & small[y0-oy:y1-oy, x0-ox:x1-ox]).sum() if y1 > y0 and x1 > x0 else 0
    return inter/max(1, big.sum()+small.sum()-inter)


def evaluate(view, pts, phi, theta, scale, f):
    """IoU of the hull's projection with the view's mask, after centroid alignment."""
    du, dv, keep = view.project(phi, pts[:, 0], pts[:, 1], pts[:, 2], theta, scale)
    keep &= (np.abs(du) < 2) & (np.abs(dv) < 2)  # points near the lens would blow the raster up
    if keep.sum() < 20:
        return 0., view.offset
    du, dv = du[keep], dv[keep]
    cx, cy = np.floor(du*f).astype(int), np.floor(dv*f).astype(int)
    x0, y0 = cx.min()-1, cy.min()-1
    splat = np.zeros((cy.max()-y0+2, cx.max()-x0+2), bool)
    splat[cy-y0, cx-x0] = True
    # Voxel centres land ~2 px apart: close the gaps, then grow by half a voxel to the hull surface.
    splat = ndimage.binary_dilation(ndimage.binary_closing(splat, np.ones((3, 3))))
    rr, cc = np.nonzero(splat)
    offset = view.centroid - np.array([cc.mean()+x0+.5, rr.mean()+y0+.5])/f
    ox, oy = x0+int(round(offset[0]*f)), y0+int(round(offset[1]*f))
    return overlap(view.low(f), splat, oy, ox), offset


def refine(views, phi, n, rounds, loose_first=True):
    for r in range(rounds):
        loose = loose_first and r == 0
        xs, ys, step = make_grid(views, phi, n)
        votes = carve(views, phi, xs, ys)
        # After the first round, outlier views no longer vote; inliers must all agree.
        active = np.array([loose or v.score >= MIN_SCORE for v in views])
        if active.sum() < 4:
            active[:] = True
        total = votes[active].sum(0)
        X, Y, Z = np.meshgrid(xs, ys, xs, indexing="ij")
        points = np.stack((X.ravel(), Y.ravel(), Z.ravel()), 1)
        f = 2/step
        updates = []
        for i, v in enumerate(views):
            others = total - votes[i] if active[i] else total
            k = active.sum() - active[i]
            pts = points[(others >= k - (max(1, k//4) if loose else 0)).ravel()]
            if len(pts) < 20:
                updates.append((v.theta, v.scale, v.offset, 0.))
                continue
            def trial(theta, scale):
                if abs(theta - v.slot) > MAX_DRIFT:
                    return -1.
                iou, _ = evaluate(v, pts, phi, theta, scale, f)
                return iou - PENALTY*np.rad2deg(abs(theta - v.slot))  # near-ties stay at the sensor angle
            best = (v.theta, v.scale)
            if not loose:  # a loose hull is too blurred to judge angles; fix framing first
                best = max([best]+[(v.theta+d, v.scale) for d in COARSE_STEPS], key=lambda p: trial(*p))
                best = max([best]+[(best[0]+d, v.scale) for d in FINE_STEPS], key=lambda p: trial(*p))
            best = max([best]+[(best[0], v.scale*s) for s in SCALES], key=lambda p: trial(*p))
            iou, offset = evaluate(v, pts, phi, *best, f)
            updates.append((*best, offset, iou))
        for v, (theta, scale, offset, score) in zip(views, updates):
            v.theta, v.scale, v.offset, v.score = theta, scale, offset, score


def hull(views, phi, n, agree=1.):
    """The visual hull: voxels inside the outlines of all views ([agree] = 1) or of that share of them."""
    xs, ys, step = make_grid(views, phi, n)
    volume = carve(views, phi, xs, ys).mean(0) >= agree - 1e-9
    labels, count = ndimage.label(volume)
    if count > 1:
        volume = labels == np.argmax(np.bincount(labels.ravel())[1:])+1
    return trim(volume, views, phi, xs, ys, step), xs, ys, step


def trim(volume, views, phi, xs, ys, step):
    """Cut the cones a same-height orbit leaves above and below the object.

    Every view looks down at the same angle, so nothing carves the spike under
    the base or over a flat top. Each view's lowest pixels are covered only by
    the base (its highest-covering layer there is the base height), so the
    highest horizontal cut that keeps all silhouettes covered is the base.
    """
    ix, iy, iz = np.nonzero(volume)
    if len(ix) == 0:
        return volume
    lows, highs = [], []
    for v in views:
        du, dv, keep = v.project(phi, xs[ix], ys[iy], xs[iz], v.theta, v.scale)
        keep &= (np.abs(du) < 2) & (np.abs(dv) < 2)
        if not keep.any():
            continue
        du, dv, iy_v = du[keep], dv[keep], iy[keep]
        px, py = np.floor(du/step).astype(int), np.floor(dv/step).astype(int)
        key = (py-py.min())*(np.ptp(px)+1) + px-px.min()
        top = np.full(key.max()+1, -1)
        bottom = np.full(key.max()+1, len(ys))
        np.maximum.at(top, key, iy_v)
        np.minimum.at(bottom, key, iy_v)
        lows.append(top[top >= 0].min())  # thin tips own few pixels: no area-based slack
        highs.append(bottom[bottom < len(ys)].max())
    if not lows:
        return volume
    lo, hi = int(np.percentile(lows, 75)), int(np.percentile(highs, 25))  # a few bad masks (shadow, blur) reach too far
    volume = volume.copy()
    volume[:, :lo] = False
    volume[:, hi+1:] = False
    return volume


def flatness(volume, ys):
    """Spread of the lowest surface: objects stand on a flat base, so a tilted guess shows up as a curved bottom."""
    columns = volume.any(1)
    inner = ndimage.binary_erosion(columns, iterations=2)
    if inner.sum() < 4:
        inner = columns
    lowest = ys[volume.argmax(1)[inner]]
    height = np.ptp(ys[volume.any((0, 2))])
    return (np.percentile(lowest, 90) - np.percentile(lowest, 10))/max(height, 1e-6)


def reconstruct(angles, masks, tilts=None, log=print):
    """tilts: each photo's camera pitch in degrees below horizontal (phone accelerometer), or None."""
    views = [View(a, m) for a, m in zip(angles, masks)]
    if tilts is not None and all(t is not None for t in tilts):
        for v, tilt in zip(views, tilts):
            # The pitch is the lens axis; the elevation is towards the object, which sits off-centre in the frame.
            v.phi = np.deg2rad(tilt) + np.arctan((v.box_centre[1] - .5)/v.focal)
    measured = views[0].phi is not None
    measured_phi = [v.phi for v in views]
    def attempt(phi):
        for v, base in zip(views, measured_phi):
            v.reset()
            if measured:  # phi is then a shared correction to the phones' tilts (their differences are kept)
                v.phi = base + phi
        refine(views, phi, 40, 3)
        agreeing = [v for v in views if v.score >= MIN_SCORE] or views
        volume, _, ys, _ = hull(agreeing, phi, 40)
        if volume.sum() < 12:
            volume, _, ys, _ = hull(agreeing, phi, 40, ROUGH_AGREE)
        if volume.sum() < 12:
            return None
        return dict(phi=phi, iou=np.mean([v.score for v in views]), flat=flatness(volume, ys),
                    params=[(v.theta, v.scale, v.offset) for v in views])
    # A curved base rules out too-shallow tilts; among the rest the views agree best at the true
    # tilt. Symmetric objects agree at any tilt, so lean towards a typical handheld 20 degrees.
    # With the phone's tilts: small shared corrections, preferring none.
    prior = 0 if measured else 20
    # Measured: a shift must earn its keep (.002 IoU per degree) to overrule the phone.
    weight = .002 if measured else .001
    pick = lambda trials: max(trials, key=lambda t: t["iou"] - weight*abs(np.rad2deg(t["phi"]) - prior))
    # A phone's tilt can be off by a lot (how it is held, a sensor quirk): coarse shared shifts too, at a cost.
    shifts = np.deg2rad(sorted({-4, -2, 0, 2, 4, *range(-50, 31, 10)}))
    trials = [t for t in map(attempt, shifts if measured else ELEVATIONS) if t]
    if not trials and measured:
        log("復元: スマホの傾きでは輪郭が重ならないため、傾きを使わずにやり直します")
        return reconstruct(angles, masks, None, log)
    if not trials:
        raise ValueError("輪郭の重なりが少ないため、カメラの高さをそろえて再撮影してください")
    flat = min(t["flat"] for t in trials) + .05
    best = pick([t for t in trials if t["flat"] <= flat])
    nearby = [] if measured else [attempt(best["phi"]+d) for d in np.deg2rad([-3, 3]) if 0 <= best["phi"]+d <= ELEVATIONS[-1]]
    best = pick([best]+[t for t in nearby if t and t["flat"] <= flat])
    phi = best["phi"]
    for v, (theta, scale, offset), base in zip(views, best["params"], measured_phi):
        v.theta, v.scale, v.offset = theta, scale, offset
        if measured:
            v.phi = base + phi
    if measured:
        phi = float(np.median([v.phi for v in views]))
    refine(views, phi, 64, 1, loose_first=False)
    used = [v for v in views if v.score >= MIN_SCORE]
    if len(used) < 6:
        used = sorted(views, key=lambda v: -v.score)[:max(6, len(used))]
    log(f"復元: 俯角{np.rad2deg(phi):.0f}度{'（スマホの傾きから）' if measured else ''}, 使用{len(used)}/{len(views)}方向, 一致度 " +
        " ".join(f"{np.rad2deg(v.slot):.0f}°:{v.score:.2f}({np.rad2deg(v.theta-v.slot):+.0f}°)" for v in views))
    volume, xs, ys, step = hull(used, phi, 96)
    rough = volume.sum() < 12 or np.mean([v.score for v in used]) < MIN_SCORE
    if volume.sum() < 12:
        log("復元: 全方向の輪郭が重なる部分がないため、3/4の方向が重なる部分を使います（大まかな推定）")
        volume, xs, ys, step = hull(used, phi, 96, ROUGH_AGREE)
    if volume.sum() < 12:
        raise ValueError("輪郭の重なりが少ないため、カメラの高さをそろえて再撮影してください")
    field = ndimage.gaussian_filter(np.pad(volume.astype("f"), 2), .8)
    for stride in (1, 2, 3, 4):
        verts, faces, _, _ = marching_cubes(field, .5, step_size=stride, allow_degenerate=False)
        if len(faces) <= MAX_FACES:
            break
    verts = (verts-2)*step + [xs[0], ys[0], xs[0]]
    lo, hi = verts.min(0), verts.max(0)
    mid, size = (lo+hi)/2, hi[1]-lo[1]
    verts = (verts - mid)/size  # height 1, centred, as the app expects
    kind, solids = fit_solid(volume, np.median([straightness(v.mask) for v in used]))
    to_model = lambda xz: (xs[0] + step*np.asarray(xz, float) - mid[[0, 2]])/size  # voxel (x, z) -> model
    for name, solid in solids.items():
        solid["center"] = to_model(solid["center"])
        if "corners" in solid:
            solid["corners"] = to_model(solid["corners"])
        for key in ("width", "depth", "radius", "top_radius"):
            if key in solid:
                solid[key] *= step/size
        fit_solid_to_photos(name, solid, used, phi, mid, size)
    if kind == "STRAIGHT":  # box or prism: whichever outline matches the photos better
        box, prism = (photo_iou(k, solids[k], used, phi, mid, size) for k in ("BOX", "PRISM"))
        log(f"復元: 写真との重なり 直方体 {box:.3f} / 三角柱 {prism:.3f}")
        kind = "PRISM" if prism > box + PRISM_MARGIN else "BOX"
    if kind == "BOX":
        refine_box(solids["BOX"], used, phi, mid, size)
    if kind == "ROUND":
        frustum = solids["FRUSTUM"]
        taper = frustum["top_radius"]/frustum["radius"]
        log(f"復元: 上下の半径比 {taper:.2f}, 半径の直線性 {frustum['linear']:.2f}")
        if taper < CONE_TAPER:
            kind = "CONE"
        elif abs(np.log(taper)) < CYLINDER_TAPER:
            kind = "CYLINDER"
        else:  # a bottle's neck is a step, not a taper: then the better of cylinder and cone
            kind = "FRUSTUM" if frustum["linear"] > LINEAR else frustum["simple"]
    overlay = {
        "rough": bool(rough),  # the photos' outlines disagree: show the result as a rough estimate
        # world = center + scale * model; project world points as View.project does.
        "model_to_world": {"center": [round(float(v), 5) for v in mid], "scale": round(float(size), 5)},
        "elevation": round(float(phi), 5),
        "views": [{"slot": int(round(v.slot*6/np.pi)) % 12, "theta": round(float(v.theta), 5),
                   "scale": round(float(v.scale), 5), "focal": round(float(v.focal), 5),
                   "elevation": round(float(phi if v.phi is None else v.phi), 5),
                   "offset": [round(float(o), 5) for o in v.offset], "used": v in used} for v in views],
        "solids": {name: describe(name, solid) for name, solid in solids.items()},
    }
    mesh = {"vertices": verts.round(4).tolist(), "faces": faces.tolist()}
    X, Y, Z = np.meshgrid(xs, ys, xs, indexing="ij")
    points = np.stack((X[volume], Y[volume], Z[volume]), 1)
    # What locate() needs to find the camera of one more photo of this object.
    scene = {"points": points[::max(1, len(points)//40000)], "phi": phi, "f": 2/step,
             "shift": best["phi"] if measured else 0., "scale": float(np.median([v.scale for v in used]))}
    return mesh, (kind, overlay["solids"][kind]["dimensions"]), overlay, scene


LOCATE_PENALTY = .001  # IoU per degree from the heading: only breaks ties (a box looks alike every 180 degrees)


def locate(scene, mask, tilt=None, heading=None):
    """Camera of a new photo of the scanned object: where the 3D shape's outline best covers the photo's.

    tilt: the phone's pitch (degrees below horizontal); heading: degrees round the object, as the orbit's slots.
    Returns the view in the overlay's format, with score = outline IoU (below MIN_SCORE: likely wrong).
    """
    view = View(0., mask)
    if tilt is not None:
        view.phi = np.deg2rad(tilt) + np.arctan((view.box_centre[1] - .5)/view.focal) + scene["shift"]
    phi, points, f = scene["phi"], scene["points"], scene["f"]
    near = lambda theta: abs((theta - np.deg2rad(heading) + np.pi) % (2*np.pi) - np.pi)
    def trial(theta, scale):
        iou, _ = evaluate(view, points, phi, theta, scale, f)
        return iou - (0 if heading is None else LOCATE_PENALTY*np.rad2deg(near(theta)))
    # All round: the gyro's heading can drift or restart between the orbit and this photo.
    thetas = np.deg2rad(np.arange(0, 360, 15))
    scales = scene["scale"]*2.**np.linspace(-1, 1, 9)  # closer or farther than during the orbit
    best = max(((t, s) for t in thetas for s in scales), key=lambda p: trial(*p))
    best = max([best]+[(best[0]+d, best[1]) for d in np.deg2rad([-5, 5])], key=lambda p: trial(*p))
    best = max([best]+[(best[0]+d, best[1]) for d in FINE_STEPS], key=lambda p: trial(*p))
    best = max([best]+[(best[0], best[1]*s) for s in SCALES], key=lambda p: trial(*p))
    score, offset = evaluate(view, points, phi, *best, f)
    theta = (best[0] + np.pi) % (2*np.pi) - np.pi
    return {"theta": round(float(theta), 5), "scale": round(float(best[1]), 5), "focal": round(float(view.focal), 5),
            "elevation": round(float(phi if view.phi is None else view.phi), 5),
            "offset": [round(float(o), 5) for o in offset], "score": round(float(score), 3)}


def describe(kind, solid):
    """The app's format: dimensions relative to the solid's height, in the order of ShapeScan's ShapeKind.

    BOX [width, height, depth], CYLINDER [radius, height], CONE [radius, height],
    FRUSTUM [top radius, bottom radius, height], PRISM [a, b, c, length] with corners giving sides a, b, c.
    Placement in model coordinates: center (x, z), y_range (base, top), yaw (BOX width direction), corners (PRISM).
    """
    bottom, top = solid["y_range"]
    h = top - bottom
    r = lambda v: round(float(v), 4)
    out = {"center": [r(v) for v in solid["center"]], "y_range": [r(bottom), r(top)]}
    if kind == "BOX":
        out.update(dimensions=[r(solid["width"]/h), 1, r(solid["depth"]/h)], yaw=r(solid["yaw"]))
    elif kind in ("CYLINDER", "CONE"):
        out["dimensions"] = [r(solid["radius"]/h), 1]
    elif kind == "FRUSTUM":
        out["dimensions"] = [r(solid["top_radius"]/h), r(solid["radius"]/h), 1]
    else:
        c = np.asarray(solid["corners"])
        sides = [np.hypot(*(c[(i+1) % 3]-c[i])) for i in range(3)]
        out.update(dimensions=[r(v/h) for v in sides] + [1], corners=[[r(x), r(z)] for x, z in c])
    return out


def outline_points(kind, solid, bottom, top):
    """Points whose projections bound the solid's outline: rims and corners, in model coordinates."""
    cx, cz = solid["center"]
    if kind in ("BOX", "PRISM"):
        if kind == "BOX":
            u, v = np.meshgrid([-solid["width"]/2, solid["width"]/2], [-solid["depth"]/2, solid["depth"]/2])
            yaw = solid["yaw"]
            rim = np.stack((cx + u*np.cos(yaw) - v*np.sin(yaw), cz + u*np.sin(yaw) + v*np.cos(yaw)), -1).reshape(-1, 2)
        else:
            rim = np.asarray(solid["corners"])
        return np.vstack([np.insert(rim, 1, y, axis=1) for y in (bottom, top)])
    a = np.linspace(0, 2*np.pi, 48, endpoint=False)
    ring = lambda radius: np.stack((cx + radius*np.cos(a), cz + radius*np.sin(a)), 1)
    top_points = {"CONE": [[cx, top, cz]], "CYLINDER": np.insert(ring(solid["radius"]), 1, top, axis=1),
                  "FRUSTUM": np.insert(ring(solid.get("top_radius", 0)), 1, top, axis=1)}[kind]
    return np.vstack([np.insert(ring(solid["radius"]), 1, bottom, axis=1), top_points])


def fit_solid_to_photos(kind, solid, views, phi, mid, size):
    """Slide the solid's base and top (and a box's or prism's size) until its outline spans each photo's mask.

    The hull narrows below the true base (what is left of the cone a same-height orbit can't carve),
    so its height overshoots; the solid's full-width base must meet the masks' lowest rows instead.
    Sizes in model units (mesh height = 1).
    """
    spans = [(v, np.nonzero(v.mask.any(1))[0][[0, -1]], np.nonzero(v.mask.any(0))[0][[0, -1]]) for v in views]
    solid["y_range"] = [-.5, .5]  # the hull's extent until heights() fits it
    def error(bottom, top, end):
        errors = []
        for v, rows, cols in spans:
            world = mid + size*outline_points(kind, solid, bottom, top)
            du, dv, _ = v.project(phi, *world.T, v.theta, v.scale)
            x, y = (v.offset[0] + du)*v.h, (v.offset[1] + dv)*v.h
            errors.append({"bottom": y.max() - rows[1], "top": y.min() - rows[0],
                           "sides": abs(x.min() - cols[0]) + abs(x.max() - cols[1])}[end])
        return abs(np.median(errors))
    # Bulging hull faces make the footprint too big: match each photo's width instead.
    if kind == "BOX":
        width, depth = solid["width"], solid["depth"]
        def sized(fw, fd):
            solid["width"], solid["depth"] = width*fw, depth*fd
            return error(-.5, .5, "sides")
        fw, fd = min(((fw, fd) for fw in np.linspace(.75, 1.1, 8) for fd in np.linspace(.75, 1.1, 8)), key=lambda f: sized(*f))
        solid["width"], solid["depth"] = width*fw, depth*fd
    elif kind == "PRISM":
        corners = np.asarray(solid["corners"])
        centre = corners.mean(0)
        def scaled(f):
            solid["corners"] = centre + (corners - centre)*f
            return error(-.5, .5, "sides")
        corners = centre + (corners - centre)*min(np.linspace(.75, 1.1, 15), key=scaled)
        def turned(angle):  # the rounded footprint gives the triangle's heading only roughly
            c, s = np.cos(angle), np.sin(angle)
            solid["corners"] = centre + (corners - centre) @ np.array([[c, s], [-s, c]])
            return photo_iou("PRISM", solid, views, phi, mid, size)
        turned(max(np.deg2rad(np.arange(-30, 31, 5)), key=turned))
    def heights():
        bottom = min(np.linspace(-.5, -.2, 31), key=lambda b: error(b, .5, "bottom"))
        top = min(np.linspace(.2, .65, 46), key=lambda t: error(bottom, t, "top"))  # a cone tip is blunted in the hull
        solid["y_range"] = [bottom, top]
    heights()
    if kind in ("CYLINDER", "CONE", "FRUSTUM"):
        # Radii from each photo's width at the rims' rows: the camera model undoes the perspective.
        def width_error(y, radius):
            errors = []
            for v, rows, cols in spans:
                cx, cz = solid["center"]
                a = np.linspace(0, 2*np.pi, 48, endpoint=False)
                ring = mid + size*np.stack((cx + radius*np.cos(a), np.full(48, y), cz + radius*np.sin(a)), 1)
                du, dv, _ = v.project(phi, *ring.T, v.theta, v.scale)
                row = int(round((v.offset[1] + dv.mean())*v.h))
                if not 0 <= row < v.h or not v.mask[row].any():
                    continue
                inside = np.nonzero(v.mask[row])[0]
                errors.append(np.ptp((v.offset[0] + du)*v.h) - (inside[-1] - inside[0]))
            return abs(np.median(errors)) if errors else np.inf
        bottom, top = solid["y_range"]
        span = top - bottom
        fit = lambda y, r0: r0*min(np.linspace(.6, 1.4, 41), key=lambda f: width_error(y, r0*f))
        low = fit(bottom + .15*span, solid["radius"])  # just above the base: its rim row is the silhouette's widest
        if kind == "CYLINDER":
            solid["radius"] = max(low, fit(top - .15*span, solid["radius"]))  # a bottle's body, not its neck
        elif kind == "CONE":
            solid["radius"] = low/.85  # measured 15% up a cone
        else:
            high = fit(top - .15*span, solid["top_radius"])
            slope = (high - low)/.7  # per unit of height fraction
            solid["radius"], solid["top_radius"] = max(low - .15*slope, 1e-3), max(high + .15*slope, 1e-3)
        heights()


def refine_box(solid, views, phi, mid, size):
    """Turn and resize a chosen box until its outlines match the photos.

    The footprint's rotated rectangle gives the heading only roughly, and the median width error
    can't tell width from depth when per-view tilts shift the views. Done only once the box has won:
    so tuned, a box would also match a triangular prism's photos as well as the prism does.
    """
    yaw, width, depth = solid["yaw"], solid["width"], solid["depth"]
    def turned(angle):
        solid["yaw"] = yaw + angle
        return photo_iou("BOX", solid, views, phi, mid, size)
    turned(max(np.deg2rad(np.arange(-15, 16, 3)), key=lambda a: turned(a) - .0005*abs(np.rad2deg(a))))
    def sized(gw, gd):
        solid["width"], solid["depth"] = width*gw, depth*gd
        return photo_iou("BOX", solid, views, phi, mid, size)
    sized(*max(((gw, gd) for gw in np.linspace(.9, 1.2, 7) for gd in np.linspace(.9, 1.2, 7)), key=lambda g: sized(*g)))


def photo_iou(kind, solid, views, phi, mid, size):
    """Mean overlap of the solid's projected outline (convex: hull of its corners) with each photo's mask."""
    scores = []
    for v in views:
        world = mid + size*outline_points(kind, solid, *solid["y_range"])
        du, dv, _ = v.project(phi, *world.T, v.theta, v.scale)
        points = np.stack(((v.offset[0] + du)*v.h, (v.offset[1] + dv)*v.h), 1)
        drawn = np.zeros(v.mask.shape, np.uint8)
        cv2.fillConvexPoly(drawn, cv2.convexHull(np.rint(points).astype(np.int32)), 1)
        scores.append(iou(drawn > 0, v.mask))
    return np.mean(scores)


def straightness(mask):
    """Share of the outline in long straight edges: a box's outline is a few lines, a cylinder's is curved."""
    contours, _ = cv2.findContours(mask.astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    outline = max(contours, key=cv2.contourArea)
    perimeter = cv2.arcLength(outline, True)
    points = cv2.approxPolyDP(outline, .004*perimeter, True)[:, 0].astype(float)
    edges = np.hypot(*np.diff(np.vstack([points, points[:1]]), axis=0).T)
    return edges[edges > .07*perimeter].sum()/perimeter


def cross(a, b):
    return a[0]*b[1] - a[1]*b[0]


def iou(shape, target):
    shape = np.broadcast_to(shape, target.shape)
    inter = (shape & target).sum()
    return inter/(shape.sum()+target.sum()-inter)


def fit_solid(volume, straight):
    """Nearest of the app's five solids, sized in voxels (x, z indices of the volume grid).

    Straight-edged or round from the photos' outlines (the hull bulges, so its footprint can't tell a
    square box from a cylinder). Straight: box or triangular prism by the footprint's shape. Round:
    cylinder, cone or frustum by how the radius changes with height (3D IoU; frustum needs a clear win).
    """
    rows = np.nonzero(volume.any((0, 2)))[0]
    solid = volume[:, rows[0]:rows[-1]+1]
    height = solid.shape[1]
    areas = solid.sum((0, 2)).astype(float)
    footprint = solid.any(1)
    points = np.argwhere(footprint)[:, ::-1].astype(np.float32)  # (z, x) as OpenCV (column, row)
    cx, cz = np.argwhere(footprint).mean(0)
    X, Z = np.meshgrid(np.arange(solid.shape[0]), np.arange(solid.shape[2]), indexing="ij")
    radial = np.hypot(X-cx, Z-cz)
    t = (np.arange(height)+.5)/height  # 0 at the base, 1 at the top
    solids = {}
    # Box: minimum rectangle, shrunk to the hull's mean cross-section.
    (bx, bz), (w, d), angle = cv2.minAreaRect(points)
    shrink = min(1, np.sqrt(areas.mean()/max(w*d, 1)))
    box = cv2.boxPoints(((bx, bz), (w*shrink, d*shrink), angle))[:, ::-1]  # (x, z)
    edges = np.diff(np.vstack([box, box[:1]]), axis=0)[:2]
    long, short = sorted(edges, key=lambda e: -np.hypot(*e))
    solids["BOX"] = dict(center=box.mean(0), width=np.hypot(*long), depth=np.hypot(*short),
                         yaw=float(np.arctan2(long[1], long[0])))
    # Prism: minimum enclosing triangle, shrunk the same way; corners counter-clockwise in (x, z).
    _, triangle = cv2.minEnclosingTriangle(points.reshape(-1, 1, 2))
    triangle = triangle.reshape(-1, 2)[:, ::-1].astype(float)  # (3, 2) or (3, 1, 2) by OpenCV version
    centre = triangle.mean(0)
    area = abs(cross(triangle[1]-triangle[0], triangle[2]-triangle[0]))/2
    triangle = centre + (triangle - centre)*min(1, np.sqrt(areas.mean()/max(area, 1)))
    if cross(triangle[1]-triangle[0], triangle[2]-triangle[0]) < 0:
        triangle = triangle[[0, 2, 1]]
    solids["PRISM"] = dict(center=centre, corners=triangle)
    # Round solids from the radius profile, ignoring the ragged ends of the hull.
    profile = np.sqrt(areas/np.pi)
    middle = (t > .1) & (t < .9)
    slope, base = np.polyfit(t[middle], profile[middle], 1)
    R = np.sqrt((areas*(1-t)**2).sum()/(np.pi*((1-t)**4).sum()))  # least squares for area = pi R^2 (1-t)^2
    solids["CYLINDER"] = dict(center=(cx, cz), radius=np.median(profile))
    solids["CONE"] = dict(center=(cx, cz), radius=R)
    solids["FRUSTUM"] = dict(center=(cx, cz), radius=max(base, 1e-3), top_radius=max(base + slope, 1e-3))
    if straight > STRAIGHT:  # the hull's rounded footprint can't tell a triangle from a square: decided on the photos
        return "STRAIGHT", solids
    # Round: decided after the radii are fitted to the photos (the hull's perspective errors fake a taper).
    residual = profile[middle] - (base + slope*t[middle])
    solids["FRUSTUM"]["linear"] = 1 - residual.var()/max(profile[middle].var(), 1e-12)
    shapes = {"CYLINDER": (radial <= solids["CYLINDER"]["radius"])[:, None, :], "CONE": radial[:, None, :] <= R*(1-t)[None, :, None]}
    solids["FRUSTUM"]["simple"] = max(shapes, key=lambda k: iou(shapes[k], solid))
    return "ROUND", solids
