import base64
import cv2
import io
import unittest
import numpy as np
from PIL import Image, ImageDraw
from server import infer_orbit


class ReconstructionTest(unittest.TestCase):
    def test_bottle_neck_survives_partial_and_full_sweeps(self):
        image = Image.new("RGB", (180, 200), "white")
        pen = ImageDraw.Draw(image)
        pen.rectangle((50, 80, 130, 175), fill="navy")
        pen.rectangle((76, 24, 104, 80), fill="navy")
        data = io.BytesIO()
        image.save(data, "JPEG")
        photo = base64.b64encode(data.getvalue()).decode()
        for n in (6, 7, 12):
            result = infer_orbit([photo]*n+[None]*(12-n), with_mesh=True)
            points = np.array(result["mesh"]["vertices"])
            faces = np.array(result["mesh"]["faces"])
            self.assertTrue(np.isfinite(points).all())
            self.assertLess(faces.max(), len(points))
            neck = points[(points[:,1]>.18)&(points[:,1]<.4)]
            body = points[(points[:,1]>-.4)&(points[:,1]<-.1)]
            ratio = np.ptp(neck[:,0])/np.ptp(body[:,0])
            self.assertGreater(ratio,.22)
            self.assertLess(ratio,.48)


class RealisticSweepTest(unittest.TestCase):
    """Perspective photos from above, with sensor angle error, framing drift and a cast shadow."""

    def test_shape_matches_ground_truth(self):
        import bench_synthetic as bench
        cases = (("box", .74, "BOX", [.8, 1, .5]), ("cone", .72, "CONE", [.4, 1]),  # 2.2.1: IoU about .62
                 ("bottle", .8, "CYLINDER", [.28, 1]))  # 2.2.1 called the bottle a cone
        for name, floor, kind, dims in cases:
            verts, faces, frames, _ = bench.sweep(name, 0)
            result = infer_orbit(frames, with_mesh=True)
            iou, _ = bench.score((verts, faces), result["mesh"])
            self.assertGreater(iou, floor, name)
            self.assertLessEqual(len(result["mesh"]["faces"]), 8000)
            self.assertEqual(result["kind"], kind)
            np.testing.assert_allclose(result["dimensions"], dims, rtol=.15, err_msg=name)

    def test_close_up_that_fills_the_frame(self):
        # Used to allocate a 250 GB raster (points near the lens) and time the app out.
        import bench_synthetic as bench
        verts, faces, frames, _ = bench.sweep("box", 0, distance=1.15)
        result = infer_orbit(frames, with_mesh=True)
        self.assertGreater(bench.score((verts, faces), result["mesh"])[0], .65)  # kind may be wrong this close

    def test_grey_object_on_white_is_not_taken_for_a_shadow(self):
        from server import silhouette
        image = Image.new("RGB", (200, 200), "white")
        ImageDraw.Draw(image).rectangle((60, 40, 140, 170), fill=(150, 150, 150))
        data = io.BytesIO()
        image.save(data, "JPEG")
        mask = silhouette(base64.b64encode(data.getvalue()).decode())
        self.assertGreater(mask.sum(), .9*81*131)


def from_app_format(kind, described):
    """The app's relative dimensions back to model units, as reconstruction.outline_points takes them."""
    bottom, top = described["y_range"]
    h = top - bottom
    d = described["dimensions"]
    solid = {"center": described["center"]}
    if kind == "BOX":
        solid.update(width=d[0]*h, depth=d[2]*h, yaw=described["yaw"])
    elif kind == "FRUSTUM":
        solid.update(top_radius=d[0]*h, radius=d[1]*h)
    elif kind == "PRISM":
        solid["corners"] = described["corners"]
    else:
        solid["radius"] = d[0]*h
    return solid


class OverlayTest(unittest.TestCase):
    """/api/v3/reconstruct: the chosen solid, drawn with each photo's camera, covers the object in that photo."""

    def test_solid_lands_on_each_photo(self):
        import bench_synthetic as bench
        from server import silhouette
        from reconstruction import View, outline_points
        for name in ("cylinder", "box", "frustum"):
            _, _, frames, _ = bench.sweep(name, 1)
            result = infer_orbit(frames, with_mesh="overlay")
            overlay = result["overlay"]
            described = overlay["solids"][result["kind"]]
            solid = from_app_format(result["kind"], described)
            mid, size = np.array(overlay["model_to_world"]["center"]), overlay["model_to_world"]["scale"]
            for v in overlay["views"]:
                mask = silhouette(frames[v["slot"]], True, True)
                view = View(v["theta"], mask)
                view.focal = v["focal"]
                du, dv, _ = view.project(v["elevation"], *(mid + size*outline_points(result["kind"], solid, *described["y_range"])).T,
                                         v["theta"], v["scale"])
                x, y = (v["offset"][0] + du)*mask.shape[0], (v["offset"][1] + dv)*mask.shape[0]
                rows, cols = np.nonzero(mask.any(1))[0], np.nonzero(mask.any(0))[0]
                misses = [y.min()-rows[0], y.max()-rows[-1], x.min()-cols[0], x.max()-cols[-1]]
                self.assertLess(np.abs(misses).max(), .08*(rows[-1]-rows[0]), (name, v["slot"], misses))


class FiveSolidsTest(unittest.TestCase):
    """Frustum and triangular prism, in the order of ShapeScan 2.0's ShapeKind."""

    def test_frustum_and_prism(self):
        import bench_synthetic as bench
        cases = (("frustum", "FRUSTUM", [.36, .24, 1], .2), ("prism", "PRISM", [.8, .806, .806, 1], .15))
        for name, kind, dims, tolerance in cases:
            result = infer_orbit(bench.sweep(name, 1)[2], with_mesh="overlay")
            self.assertEqual(result["kind"], kind)
            np.testing.assert_allclose(sorted(result["dimensions"][:-1]), sorted(dims[:-1]), rtol=tolerance, err_msg=name)
            self.assertEqual(result["dimensions"][-1], 1)
            if kind == "PRISM":
                c = np.array(result["overlay"]["solids"]["PRISM"]["corners"])
                self.assertGreater((c[1]-c[0])[0]*(c[2]-c[0])[1] - (c[1]-c[0])[1]*(c[2]-c[0])[0], 0)  # counter-clockwise

    def test_phone_tilt_sets_each_view(self):
        import bench_synthetic as bench
        tilts = []
        _, _, frames, _ = bench.sweep("cylinder", 0, wobble=5, tilts=tilts)
        frames[3] = None
        tilts[3] = None
        result = infer_orbit(frames, with_mesh="overlay", tilts=tilts)
        elevations = {v["slot"]: v["elevation"] for v in result["overlay"]["views"]}
        self.assertNotIn(3, elevations)
        self.assertGreater(np.ptp(list(elevations.values())), np.deg2rad(2))  # per photo, not one shared angle
        self.assertEqual(result["kind"], "CYLINDER")

    def test_bad_tilt_is_rejected(self):
        from server import tilts
        with self.assertRaises(ValueError):
            tilts({"images": [None]*12, "tilt": [20]*11})
        with self.assertRaises(ValueError):
            tilts({"images": [None]*12, "tilt": ["x"]*12})
        self.assertIsNone(tilts({"images": [None]*12}))


class LocateTest(unittest.TestCase):
    """/api/v3/locate: one more photo, from between the orbit's directions and closer, gets a camera that fits it."""

    def test_new_photo_gets_its_camera(self):
        import bench_synthetic as bench
        from server import locate_photo, silhouette
        from reconstruction import View, outline_points
        for name in ("box", "cylinder"):
            tilts = []
            verts, faces, frames, _ = bench.sweep(name, 1, tilts=tilts)
            result = infer_orbit(frames, with_mesh="overlay", tilts=tilts)
            azimuth, elevation = np.deg2rad(75), np.deg2rad(32)
            photo = bench.render(verts, faces, azimuth, elevation, 1.4, np.array([0, .5, 0]), np.random.default_rng(3))
            _, forward, _, _ = bench.camera(azimuth, elevation, 1., np.array([0, .5, 0]))
            tilt = float(np.rad2deg(np.arcsin(-forward[1])))
            v = locate_photo({"scene_id": result["scene_id"], "image": photo, "tilt": tilt, "heading": 85})["view"]
            self.assertGreater(v["score"], .85, name)
            # The chosen solid drawn with that camera spans the object in the new photo.
            described = result["overlay"]["solids"][result["kind"]]
            solid = from_app_format(result["kind"], described)
            m2w = result["overlay"]["model_to_world"]
            mask = silhouette(photo, True, True)
            view = View(v["theta"], mask)
            view.focal = v["focal"]
            world = np.array(m2w["center"]) + m2w["scale"]*outline_points(result["kind"], solid, *described["y_range"])
            du, dv, _ = view.project(v["elevation"], *world.T, v["theta"], v["scale"])
            x, y = (v["offset"][0] + du)*mask.shape[0], (v["offset"][1] + dv)*mask.shape[0]
            rows, cols = np.nonzero(mask.any(1))[0], np.nonzero(mask.any(0))[0]
            misses = [y.min()-rows[0], y.max()-rows[-1], x.min()-cols[0], x.max()-cols[-1]]
            self.assertLess(np.abs(misses).max(), .08*(rows[-1]-rows[0]), (name, misses, v))

    def test_unknown_scene_is_explained(self):
        from server import locate_photo
        with self.assertRaisesRegex(ValueError, "もう一度スキャン"):
            locate_photo({"scene_id": "nope", "image": ""})


class RealWorldTest(unittest.TestCase):
    """Phones give a few bad outlines or off tilts: still a (rough) result, not 'retake'."""

    def test_bad_outlines_and_tilts_still_reconstruct(self):
        import bench_synthetic as bench
        verts, faces, frames, _ = bench.sweep("cylinder", 0)
        bad = frames[:]
        corner = np.zeros((640, 480, 3), np.uint8) + 235
        corner[20:120, 20:90] = (40, 40, 160)  # another object, in a corner
        ok, jpeg = cv2.imencode(".jpg", corner)
        for slot in (2, 6, 9):
            bad[slot] = base64.b64encode(jpeg.tobytes()).decode()
        result = infer_orbit(bad, with_mesh="overlay", tilts=[70.] * 12)  # far steeper than the 20 degrees shot
        self.assertIn(result["kind"], ("CYLINDER", "FRUSTUM", "CONE"))
        self.assertIn("rough", result["overlay"])
