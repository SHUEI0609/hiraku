import math
import unittest
from PIL import Image, ImageDraw
from test_server import photo
from server import infer_orbit
import io
import base64


def box_views():
    frames = []
    for i in range(12):
        a = math.pi*i/6
        half = int(50*abs(math.cos(a)) + 33*abs(math.sin(a)))
        img = Image.new("RGB", (200, 200), "white")
        ImageDraw.Draw(img).rectangle((100-half, 40, 100+half, 160), fill="brown")
        data = io.BytesIO()
        img.save(data, "JPEG")
        frames.append(base64.b64encode(data.getvalue()).decode())
    return frames


class OrbitTest(unittest.TestCase):
    def test_box(self):
        frames = box_views()
        for seq in (frames, frames[::-1], frames[3:] + frames[:3]):
            self.assertEqual(infer_orbit(seq)["kind"], "BOX")

    def test_round(self):
        self.assertEqual(infer_orbit([photo("rectangle")]*12)["kind"], "CYLINDER")
        self.assertEqual(infer_orbit([photo("triangle")]*12)["kind"], "CONE")

    def test_partial_sweep_preserves_angles(self):
        frames = box_views()
        for count in (6, 7, 8):
            partial = [frame if (i-9) % 12 < count else None for i, frame in enumerate(frames)]
            self.assertEqual(infer_orbit(partial)["kind"], "BOX")
        with self.assertRaises(ValueError):
            infer_orbit(frames[:5] + [None]*7)

    def test_missing(self):
        with self.assertRaises(ValueError):
            infer_orbit([photo("empty")]*12)
