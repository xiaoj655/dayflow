"""Evaluate subject-wise and export the two compact on-watch classifiers."""
import json

import numpy as np
from sklearn.ensemble import RandomForestClassifier
from sklearn.metrics import cohen_kappa_score, confusion_matrix, f1_score
from sklearn.model_selection import GroupKFold

from prepare import FEATURES, WORK


SOURCE = ('Contains information from Walch, O. (2019). Motion and heart rate from a '
          'wrist-worn wearable and labeled sleep from polysomnography (version 1.0.0). '
          'PhysioNet. https://doi.org/10.13026/hmhs-py35 which is made available under '
          'the ODC Attribution License https://opendatacommons.org/licenses/by/1-0/.')
CLASSES = {'wake': ['wake', 'sleep'], 'stages': ['wake', 'light', 'deep', 'rem']}


def forest(target):
    # Full inverse-frequency weighting overcalls wake. Compute weights only on
    # this fold's training subjects to avoid relying on held-out prevalences.
    counts = np.bincount(target)
    weights = dict(enumerate(np.sqrt(counts.max() / counts)))
    return RandomForestClassifier(n_estimators=32, max_depth=9, max_leaf_nodes=96,
                                  min_samples_leaf=30, class_weight=weights,
                                  random_state=42, n_jobs=1)


def export(model, name, path):
    trees = []
    for estimator in model.estimators_:
        tree = estimator.tree_
        nodes = []
        for i in range(tree.node_count):
            if tree.children_left[i] == -1:
                values = tree.value[i, 0]
                nodes.append([-1, *(values / values.sum()).round(7).tolist()])
            else:
                nodes.append([int(tree.feature[i]), float(tree.threshold[i]),
                              int(tree.children_left[i]), int(tree.children_right[i])])
        trees.append(nodes)
    payload = dict(version=f'{name}-v1', classes=CLASSES[name], features=FEATURES,
                   source=SOURCE, trees=trees)
    path.write_text(json.dumps(payload, allow_nan=False, separators=(',', ':')) + '\n', encoding='utf8')


def predict(path, x):
    # Exercise the serialized model, including rounding and the <= split rule.
    data = json.loads(path.read_text(encoding='utf8'))
    probabilities = np.zeros((len(x), len(data['classes'])))
    for tree in data['trees']:
        pending = [(0, np.arange(len(x)))]
        while pending:
            index, rows = pending.pop()
            node = tree[index]
            if node[0] < 0:
                probabilities[rows] += node[1:]
            else:
                feature, threshold, left, right = node
                le = x[rows, feature].astype(float) <= threshold
                pending.extend(((left, rows[le]), (right, rows[~le])))
    return probabilities / len(data['trees'])


def report(name, truth, pred):
    matrix = confusion_matrix(truth, pred)
    print(name, len(pred), 'epochs')
    print(matrix)
    print('recall', (matrix.diagonal() / matrix.sum(axis=1)).round(4))
    print('F1', f1_score(truth, pred, average=None).round(4),
          'kappa', round(cohen_kappa_score(truth, pred), 4))


def train():
    with np.load(WORK / 'epochs.npz') as data:
        if tuple(data['names']) != FEATURES:
            raise ValueError('Run prepare.py again for the current feature schema')
        x, psg, groups = data['x'], data['psg'], data['groups']
    print('PSG windows:', len(psg), 'participants:', np.unique(groups).size)
    # Skip -1 and undocumented 4 codes instead of inventing a target.
    labelled = np.isin(psg, (0, 1, 2, 3, 5))
    valid = labelled & np.all(np.isfinite(x), axis=1)
    print('Documented labels:', labelled.sum(), 'usable:', valid.sum())
    x, groups, psg = x[valid], groups[valid], psg[valid]
    y = {'wake': (psg > 0).astype(int), 'stages': np.array([0, 1, 1, 2, -1, 3])[psg]}
    folds = list(GroupKFold(n_splits=5).split(x, groups=groups))
    results = {}
    sample = np.array([[.003, .02, 1.25, -2, .003, .005, .006, -2.5, 1.7, 2.8]], dtype=np.float32)
    for name in CLASSES:
        probabilities = np.empty((len(x), len(CLASSES[name])))
        for train_rows, test_rows in folds:
            target = y[name][train_rows]
            model = forest(target).fit(x[train_rows], target)
            probabilities[test_rows] = model.predict_proba(x[test_rows])
        report(name, y[name], probabilities.argmax(axis=1))
        results[name] = probabilities
        path = WORK / f'{name}.json'
        final = forest(y[name]).fit(x, y[name])
        export(final, name, path)
        np.testing.assert_allclose(predict(path, x), final.predict_proba(x), rtol=0, atol=1e-7)
        print(path.name, path.stat().st_size, 'bytes, synthetic vector output', predict(path, sample))

    # Replicate the watch's two-step decision. Sleep without a confident stage
    # is reported as such, never silently counted as light sleep.
    scores = results['stages']
    wake = results['wake'][:, 0] >= .5
    delta_minutes = np.bincount(groups, weights=((~wake).astype(int) - y['wake']) / 2)
    print('Sleep minutes over valid windows, mean signed error', round(delta_minutes.mean(), 2),
          'MAE', round(np.abs(delta_minutes).mean(), 2))
    stage = scores.argmax(axis=1)
    scored = wake | ((stage != 0) & (scores.max(axis=1) >= .4))
    print('Cascade coverage', round(scored.mean(), 4), 'unassigned sleep', (~scored).sum())
    report('cascade (assigned only)', y['stages'][scored], np.where(wake, 0, stage)[scored])


if __name__ == '__main__':
    train()
