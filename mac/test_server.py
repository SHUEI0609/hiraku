import base64
import io
import json
import threading
import unittest
from urllib.request import urlopen
from urllib.error import HTTPError
from http.server import ThreadingHTTPServer
from PIL import Image, ImageDraw
from server import Handler


def photo(shape):
    im = Image.new("RGB", (256, 256), "white")
    draw = ImageDraw.Draw(im)
    if shape == "triangle":
        draw.polygon([(128, 35), (48, 211), (208, 211)], fill="navy")
    elif shape == "circle":
        draw.ellipse((48, 48, 208, 208), fill="navy")
    elif shape == "rectangle":
        draw.rectangle((48, 35, 208, 211), fill="navy")
    out = io.BytesIO()
    im.save(out, "JPEG")
    return base64.b64encode(out.getvalue()).decode()


class ServerTest(unittest.TestCase):
    def test_android_protocol(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            url = f"http://127.0.0.1:{server.server_port}/infer"
            for side, top, expected in [
                ("rectangle", "rectangle", "BOX"),
                ("rectangle", "circle", "CYLINDER"),
                ("triangle", "circle", "CONE"),
            ]:
                with self.subTest(expected=expected):
                    body = json.dumps({"images": [photo(side), photo(side), photo(top)]}).encode()
                    with urlopen(url, body) as response:
                        data = json.load(response)
                    self.assertEqual(data["kind"], expected)
                    self.assertTrue(all(v > 0 for v in data["dimensions"]))
            with self.assertRaises(HTTPError) as caught:
                urlopen(url, json.dumps({"images": [photo("empty")]*3}).encode())
            self.assertEqual(caught.exception.code, 422)
        finally:
            server.shutdown()
            thread.join()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
