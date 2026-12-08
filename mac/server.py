"""Three orthogonal silhouettes, ordered front, side and top."""
import base64
import io
import json
import shutil
import time
from pathlib import Path
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import cv2
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import numpy as np
from PIL import Image, UnidentifiedImageError
from scipy import ndimage

MAX_REQUEST = 8 * 1024 * 1024
SCENES = {}  # scene id -> what /api/v3/locate needs; the latest few scans, in memory only
KEEP_SCENES = 4
CAPTURES = Path(__file__).resolve().parent / "captures"  # each scan's photos, to reproduce real-world failures
KEEP_CAPTURES = 20


def save_capture(request, outcome):
    """captures/<time>/: the photos, the phone's tilts and what came of them. Only the latest few are kept."""
    try:
        folder = CAPTURES / time.strftime("%Y%m%d-%H%M%S")
        folder.mkdir(parents=True, exist_ok=True)
        for slot, image in enumerate(request.get("images") or []):
            if isinstance(image, str):
                (folder / f"slot{slot:02d}.jpg").write_bytes(base64.b64decode(image.split(",")[-1]))
        (folder / "scan.json").write_text(json.dumps({"tilt": request.get("tilt"), "outcome": outcome}, ensure_ascii=False, indent=1))
        for old in sorted(p for p in CAPTURES.iterdir() if p.is_dir())[:-KEEP_CAPTURES]:
            shutil.rmtree(old, ignore_errors=True)
        print(f"保存: {folder}", flush=True)
    except (OSError, ValueError, TypeError, AttributeError) as exc:  # a full disk must not cost the user their result
        print(f"保存できませんでした: {exc}", flush=True)


def without_shadow(rgb, background, binary):
    """Drop pixels that are a darker copy of the background colour (cast shadows).

    A grey object on a white table looks the same, so keep the mask if most of it would go.
    """
    lum, base = rgb.sum(2), np.sum(background, -1)
    ratio = lum/np.maximum(base, 1)
    chroma = np.linalg.norm(rgb/np.maximum(lum, 1)[..., None] - background/np.maximum(base, 1)[..., None], axis=-1)
    kept = binary & ~((ratio > .3) & (ratio < .92) & (chroma < .04))
    kept = ndimage.binary_opening(kept)  # faint shadow rims leave 1-px wisps
    return kept if kept.sum() >= .5*binary.sum() else binary


def silhouette(encoded, preserve_holes=False, full=False):
    """Object mask cropped to its bounding box, or the whole frame when full=True."""
    raw = base64.b64decode(encoded, validate=True)
    with Image.open(io.BytesIO(raw)) as image:
        if image.width * image.height > 4_000_000:
            raise ValueError("画像が大きすぎます")
        image.thumbnail((384, 384))
        rgb = np.asarray(image.convert("RGB"), dtype=float)
    edges = np.concatenate((rgb[0], rgb[-1], rgb[:, 0], rgb[:, -1]))
    background = np.median(edges, axis=0)
    distance = np.linalg.norm(rgb - background, axis=2)
    cutoff = max(24, np.percentile(np.linalg.norm(edges-background, axis=1), 90) + 12)
    def central_component(binary):
        labels, count = ndimage.label(ndimage.binary_closing(binary, iterations=2))
        h, w = binary.shape
        candidates = []
        for idx, bounds in enumerate(ndimage.find_objects(labels), 1):
            if bounds is None:
                continue
            y, x = bounds
            if min(x.start, y.start, w-x.stop, h-y.stop) <= 2 or min(x.stop-x.start, y.stop-y.start) < 8:
                continue
            area = (labels[bounds] == idx).sum()/(h*w)
            dx = (x.start+x.stop)/(2*w)-.5
            dy = (y.start+y.stop)/(2*h)-.5
            if .018 <= area <= .83 and abs(dx)<.32 and abs(dy)<.32:
                candidates.append((area/(1+12*(dx*dx+dy*dy)), (idx, bounds)))
        if candidates:
            idx, bounds = max(candidates, key=lambda item:item[0])[1]
            region = labels == idx
            region = region if preserve_holes else ndimage.binary_fill_holes(region)
            return region if full else region[bounds]
        return None

    # A wall and tabletop can have very different colors at the image border.
    # A per-row background estimate preserves the transition between them.
    h, w = distance.shape
    k = max(1,w//24)
    left = np.median(rgb[:, :k],axis=1)
    right = np.median(rgb[:, -k:],axis=1)
    t = np.linspace(0,1,w)[None,:,None]
    local = left[:,None,:]*(1-t)+right[:,None,:]*t
    # Shadows fall on the surface right there, so judge them against the per-row colour.
    subject = central_component(without_shadow(rgb, local, distance > cutoff))
    if subject is not None:
        return subject
    residual = np.linalg.norm(rgb-local,axis=2)
    local_cut = max(12., np.percentile(np.concatenate((residual[:,:k],residual[:,-k:]),axis=1),90)+7.)
    subject = central_component(without_shadow(rgb, local, residual > local_cut))
    if subject is not None:
        return subject
    if min(h,w) >= 32 and np.percentile(residual,98)>12:
        margin = max(3,min(h,w)//18)
        mask = np.zeros((h,w),np.uint8)
        cv2.grabCut(rgb.astype(np.uint8),mask,(margin,margin,w-2*margin,h-2*margin),
                    None,None,4,cv2.GC_INIT_WITH_RECT)
        subject = central_component((mask & 1) != 0)
        if subject is not None:
            return subject
    raise ValueError("対象を背景から分離できません。対象と色の違う背景を使い、中央に大きく写してください")


def taper(mask):
    widths = mask.sum(axis=1)
    n = len(widths)
    return np.mean(widths[n//8:n//4]) / max(1, np.mean(widths[3*n//4:7*n//8]))


def top_fill(mask):
    # Minimum-area enclosing rectangle makes the score insensitive to camera roll.
    y, x = np.where(mask ^ ndimage.binary_erosion(mask))
    area = float("inf")
    for angle in np.deg2rad(np.arange(0, 90, 2)):
        c, s = np.cos(angle), np.sin(angle)
        area = min(area, (np.ptp(c*x+s*y)+1)*(np.ptp(c*y-s*x)+1))
    return mask.sum()/area


def infer(images):
    if not isinstance(images, list) or len(images) != 3:
        raise ValueError("正面・真横・真上の3枚が必要です")
    front, side, top = map(silhouette, images)
    width = front.shape[1]/front.shape[0]
    depth = side.shape[1]/side.shape[0]
    fill = top_fill(top)
    slopes = [taper(front), taper(side)]
    if fill > .90 and min(slopes) > .70:
        kind, dims = "BOX", [width, 1, depth]
    elif .69 <= fill <= .86 and max(slopes) < .56:
        kind, dims = "CONE", [(width+depth)/4, 1]
    elif .69 <= fill <= .86 and all(.75 < s < 1.30 for s in slopes):
        kind, dims = "CYLINDER", [(width+depth)/4, 1]
    else:
        raise ValueError("3方向の輪郭から形を絞れません。撮影角度と背景を確認してください")
    return {"kind": kind, "dimensions": [round(v, 4) for v in dims]}


def infer_orbit(images, with_mesh=False, tilts=None):
    """tilts: optional camera pitch per slot (degrees below horizontal) from the phone's accelerometer."""
    """Fit projected widths for upright objects in an azimuth-indexed sweep."""
    if not isinstance(images, list) or len(images) != 12:
        raise ValueError("一周分の12方向の画像が必要です")
    angles, ratios, slopes, kept = [], [], [], []
    masks = []
    failures = Counter()
    def segment(encoded):
        try:
            return silhouette(encoded, preserve_holes=with_mesh, full=True)
        except ValueError as exc:
            return exc
    # Close-ups fall through to grabCut (~1.5 s a photo); OpenCV releases the GIL, so use every core.
    with ThreadPoolExecutor() as pool:
        frames = list(pool.map(lambda encoded: None if encoded is None else segment(encoded), images))
    for i, frame in enumerate(frames):
        if frame is None:
            continue
        if isinstance(frame, ValueError):
            failures[str(frame)] += 1
            continue
        masks.append(frame)
        mask = frame[ndimage.find_objects(frame.astype(np.uint8))[0]]
        angles.append(np.pi*i/6)
        kept.append(i)
        ratios.append(mask.shape[1]/mask.shape[0])
        slopes.append(taper(mask))
    if len(ratios) < 6 or len({round(a * 6 / np.pi) % 6 for a in angles}) < 3:
        received = sum(frame is not None for frame in images)
        detail = failures.most_common(1)[0][0] if failures else "物体の周りをもう少し広く回ってください"
        raise ValueError(f"受信{received}方向のうち、輪郭を取得できたのは{len(masks)}方向です（必要6方向以上）。{detail}")
    width = np.asarray(ratios)
    angle = np.asarray(angles)
    diameter = np.median(width)
    round_error = np.median(np.abs(width-diameter)) / diameter
    best_error = float("inf")
    sides = None
    for phase in np.linspace(0, np.pi/2, 48, endpoint=False):
        design = np.stack((np.abs(np.cos(angle-phase)), np.abs(np.sin(angle-phase))), axis=1)
        fit = np.linalg.lstsq(design, width, rcond=None)[0]
        error = np.median(np.abs(design @ fit-width)) / diameter
        if np.all(fit > .025) and error < best_error:
            best_error, sides = error, fit
    slope = np.median(slopes)
    if slope < .56 and round_error < .13:
        kind, dims = "CONE", [diameter/2, 1]
    elif .73 < slope < 1.32 and best_error < .10 and best_error + .023 < round_error:
        kind, dims = "BOX", [max(sides), 1, min(sides)]
    elif .73 < slope < 1.32 and round_error < .09:
        kind, dims = "CYLINDER", [diameter/2, 1]
    elif with_mesh:
        kind, dims = None, []
    else:
        raise ValueError("形を絞れません。物を中央に保ち、ほぼ同じ高さから一周してください")
    result = {"kind": kind, "dimensions": [round(float(v), 4) for v in dims]}
    if with_mesh:
        from reconstruction import reconstruct
        # The 3D shape is far more reliable than the per-photo width ratios above.
        slot_tilts = [tilts[i] for i in kept] if tilts else None
        result["mesh"], (result["kind"], result["dimensions"]), overlay, scene = reconstruct(angles, masks, slot_tilts)
        if with_mesh == "overlay":
            result["overlay"] = overlay
            result["scene_id"] = uuid.uuid4().hex
            SCENES[result["scene_id"]] = scene
            for old in list(SCENES)[:-KEEP_SCENES]:
                del SCENES[old]
    return result


def locate_photo(request):
    """/api/v3/locate: the camera of one more photo of a scanned object, so the app can stand the solid on it."""
    from reconstruction import locate
    scene = SCENES.get(request.get("scene_id"))
    if scene is None:
        raise ValueError("Macに解析結果が残っていません（Macを再起動した場合など）。もう一度スキャンして解析してください")
    tilt, heading = request.get("tilt"), request.get("heading")
    if tilt is not None and (not isinstance(tilt, (int, float)) or not -10 <= tilt <= 80):
        raise ValueError("tilt は -10〜80 度の数値にしてください")
    if heading is not None and not isinstance(heading, (int, float)):
        raise ValueError("heading は度の数値にしてください")
    mask = silhouette(request["image"], preserve_holes=True, full=True)
    return {"view": locate(scene, mask, tilt, heading)}


def tilts(request):
    """Validated phone tilts: 12 numbers in degrees (or nulls), else None."""
    values = request.get("tilt")
    if values is None:
        return None
    if not isinstance(values, list) or len(values) != len(request["images"]):
        raise ValueError("tilt は画像と同じ数の配列にしてください")
    if any(v is not None and (not isinstance(v, (int, float)) or not -10 <= v <= 80) for v in values):
        raise ValueError("tilt は -10〜80 度の数値にしてください")
    return values


class Handler(BaseHTTPRequestHandler):
    def reply(self, status, data):
        payload = json.dumps(data, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path == "/":
            self.reply(200, {"status": "ShapeScan Mac 接続OK"})
        else:
            self.reply(404, {"error": "unknown path"})

    def do_POST(self):
        if self.path not in ("/infer", "/orbit", "/reconstruct", "/api/v3/reconstruct", "/api/v3/locate"):
            return self.reply(404, {"error": "unknown path"})
        start = time.time()
        request = None
        try:
            length = int(self.headers.get("Content-Length", 0))
            if not 0 < length <= MAX_REQUEST:
                return self.reply(413, {"error": "画像サイズを確認してください"})
            print(f"受信: {self.path} {length//1024}KB 処理中…", flush=True)
            request = json.loads(self.rfile.read(length))
            if self.path == "/infer":
                result = infer(request["images"])
            elif self.path == "/api/v3/locate":
                result = locate_photo(request)
            else:  # v3 app also gets cameras and solid placement to draw over the photos; 2.2 app keeps its format
                mesh = {"/orbit": False, "/reconstruct": True, "/api/v3/reconstruct": "overlay"}[self.path]
                result = infer_orbit(request["images"], with_mesh=mesh, tilts=tilts(request) if mesh == "overlay" else None)
        except (ValueError, TypeError, KeyError, AttributeError, OSError, UnidentifiedImageError, Image.DecompressionBombError) as exc:
            if self.path == "/api/v3/reconstruct" and isinstance(request, dict):
                save_capture(request, {"error": str(exc)})
            return self.reply(422, {"error": str(exc)})
        if self.path == "/api/v3/reconstruct":
            save_capture(request, {"kind": result["kind"], "dimensions": result["dimensions"], "rough": result["overlay"]["rough"]})
        print(f"完了: {time.time()-start:.1f}秒", flush=True)
        self.reply(200, result)


if __name__ == "__main__":
    print("ShapeScan Mac サーバー / ポート8766 / 終了は Control+C", flush=True)
    ThreadingHTTPServer(("0.0.0.0", 8766), Handler).serve_forever()
