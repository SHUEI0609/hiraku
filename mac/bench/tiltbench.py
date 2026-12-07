import os, sys; sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
import numpy as np, warnings; warnings.filterwarnings('ignore')
import bench_synthetic as B
from server import infer_orbit
rng = np.random.default_rng(7)
rows = []
for name in ('box','cylinder','cone','prism','frustum','mug'):
    for seed in (0,1):
        tilts = []
        verts, faces, frames, el = B.sweep(name, seed, wobble=5, tilts=tilts)
        noisy = [t + rng.normal(0, 1.5) for t in tilts]  # phone accelerometer: about 1-2 degrees
        a = infer_orbit(frames, with_mesh="overlay")
        b = infer_orbit(frames, with_mesh="overlay", tilts=noisy)
        sa, sb = B.score((verts, faces), a['mesh'])[0], B.score((verts, faces), b['mesh'])[0]
        rows.append((sa, sb))
        print(name, seed, 'no tilt', a['kind'], round(sa,3), '| with tilt', b['kind'], round(sb,3), flush=True)
print('mean IoU without %.3f with %.3f' % tuple(np.mean(rows, 0)))
