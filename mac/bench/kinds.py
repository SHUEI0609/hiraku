import os, sys; sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
import warnings; warnings.filterwarnings('ignore')
import bench_synthetic as B
from server import infer_orbit
names = sys.argv[1].split(',')
for d in [float(x) for x in sys.argv[2].split(",")] if len(sys.argv) > 2 else (1.9, 1.15):
    for name in names:
        for s in (0, 1):
            r = infer_orbit(B.sweep(name, s, distance=d)[2], with_mesh=True)
            print('RESULT', d, name, s, r['kind'], r['dimensions'], flush=True)
