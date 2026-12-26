"""Offline checks for the packaged sleep forests and optional training environment."""
from array import array
from io import BytesIO
import json
import math
from pathlib import Path
import unittest

try:
    import numpy as np
except ImportError:
    np = None

ASSETS = Path(__file__).resolve().parents[1] / 'android/app/src/main/assets/sleep'


class ForestAssetsTest(unittest.TestCase):
    def test_vote_on_synthetic_window(self):
        x = array('f', [.003, .02, 1.25, -2, .003, .005, .006, -2.5, 1.7, 2.8])
        vectors = {
            'wake': (['wake', 'sleep'], [.26320766, .73679234]),
            'stages': (['wake', 'light', 'deep', 'rem'], [.16026108, .44088852, .0448691, .35398129]),
        }
        self.assertTrue((ASSETS / 'wake.json').is_file())
        for path in ASSETS.glob('*.json'):
            with self.subTest(path=path):
                model = json.loads(path.read_text(encoding='utf8'))
                labels, expected = vectors[path.stem]
                self.assertEqual(model['classes'], labels)
                self.assertEqual(model['version'], path.stem + '-v1')
                self.assertEqual(model['features'], [
                    'accStd', 'accMax', 'hrStd', 'hrDelta', 'motion3',
                    'motion11', 'motion31', 'hrMean11', 'hrStd11', 'hrStd31',
                ])
                self.assertIn('opendatacommons.org/licenses/by/1-0/', model['source'])
                totals = [0.0] * len(labels)
                for tree in model['trees']:
                    for i, node in enumerate(tree):
                        if node[0] == -1:
                            self.assertEqual(len(node), len(labels) + 1)
                            self.assertTrue(all(0 <= p <= 1 for p in node[1:]))
                            self.assertAlmostEqual(sum(node[1:]), 1, places=6)
                        else:
                            feature, threshold, left, right = node
                            self.assertIn(feature, range(len(x)))
                            self.assertTrue(math.isfinite(threshold))
                            self.assertTrue(i < left < len(tree) and i < right < len(tree))
                    node = tree[0]
                    while node[0] != -1:
                        feature, threshold, left, right = node
                        node = tree[left if x[feature] <= threshold else right]
                    totals = [a + p for a, p in zip(totals, node[1:])]
                for total, target in zip(totals, expected):
                    self.assertAlmostEqual(total / len(model['trees']), target, places=6)


@unittest.skipIf(np is None, 'Requires the optional sleep model training environment')
class PrepareTest(unittest.TestCase):
    def test_empty_hr_gaps_expire_90_seconds_after_last_sample(self):
        from scripts.sleep_model.prepare import heart_epochs
        mean, std = heart_epochs(BytesIO(b'-10,100\n0,60\n0,60\n20,64\n120,70\n'), 5)
        np.testing.assert_allclose(mean, [62, 64, 64, np.nan, 70])
        np.testing.assert_allclose(std, [2, 0, 0, 0, 0])

    def test_accelerometer_coverage_is_counted_after_subsampling(self):
        from scripts.sleep_model.prepare import motion_epochs
        rows = [f'{t / 10} 0 0 1.1\n' for t in range(150)]
        rows += [f'{30 + t / 10} 0 0 1.0\n' for t in range(149)] * 2
        std, peak = motion_epochs(BytesIO(''.join(rows).encode()), 2)
        np.testing.assert_allclose(std, [0, np.nan], atol=1e-10)
        np.testing.assert_allclose(peak, [.1, np.nan])

    def test_only_valid_epochs_contribute_to_centered_windows(self):
        from scripts.sleep_model.prepare import features
        acc = np.array([.01, np.nan, .03])
        hr = np.array([60., 170., 70.])
        x = features(acc, acc, hr, np.zeros(3))
        np.testing.assert_allclose(x[0], [.01, .01, 0, -5, .01, .02, .02, 0, 5, 5])
        self.assertTrue(np.isnan(x[1]).all())
        self.assertTrue(np.isnan(features(acc, acc, np.zeros(3), np.zeros(3))).all())
