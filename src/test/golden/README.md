# Golden snapshot tests

These tests guard the reader against unintended changes while it is refactored.

For each CZI file of a public corpus, and for each of 4 reader configurations, a text
*snapshot* describes everything a user of the reader can observe. Snapshots of the current
code are compared with the *golden* snapshots stored in [`snapshots/`](snapshots), which were
produced by an earlier version of the reader:

- no difference: the change did not alter anything users can see;
- a difference: either a regression, or an intended change. In the second case, update the
  golden files in the same commit, so that the commit shows exactly what changed.

## What a snapshot contains

See [`ReaderSnapshot`](../java/ch/epfl/biop/formats/in/golden/ReaderSnapshot.java):

- series count, used files, lattice light sheet flag, rotation/illumination/phase labels;
- for each series and resolution level: sizes, pixel type, bits per pixel, flags,
  optimal tile size, fill color, CZI dimensions (`getDimensions`, used by bigdataviewer-image-loaders);
- checksums of the first, middle and last planes (whole planes up to 16 MB, otherwise three
  512x512 tiles), plus an off-grid region of odd size, and the lookup tables after each plane;
- `callerBuffer`: whether reading two planes into the same caller-owned buffer gives the
  right pixels (`INCONSISTENT` reveals the sub-block cache bug);
- `copy`: whether a reader obtained with `copy()` reads the same pixels;
- the number of original metadata entries and a checksum of them (the content itself is too large);
- the OME-XML, one element per line, attributes sorted, numbers rounded to 10 significant digits,
  without the Bio-Formats version and the random UUID.

Errors are written into the snapshot instead of failing it, so files the reader cannot open
are covered too. Timings are not part of the snapshot: they go to `target/golden/timings.tsv`.

## Configurations

| Name | autostitch | stitch scenes | flattened resolutions |
|---|---|---|---|
| `stitch_true.flat_false` | yes | no | no (as in bigdataviewer-image-loaders) |
| `stitch_false.flat_false` | no | no | no |
| `stitch_true.flat_true` | yes | no | yes |
| `scenes_true.flat_false` | yes | yes | no |

## Corpus

[`corpus.txt`](corpus.txt) lists the files, in three cumulative tiers, all with golden snapshots:

| Tier | Files | Download |
|---|---|---|
| `small` | 62, covering all features | 1.2 GB |
| `medium` | 84, files up to about 1 GB | 8.8 GB |
| `full` | 93, all the files of `CompareReader` | 33 GB |

Once the files are downloaded, `small` runs in about 25 s and `full` in about 4 minutes. Files are
downloaded on first use into `~/CachedSamples`, the folder `CompareReader` already uses.

## Running

The tests are skipped unless a tier is given:

```
# compare with the golden snapshots
mvn test -Dtest=GoldenSnapshotTest -Dgolden.tier=small

# after an intended change: rewrite the golden snapshots, then review them with git diff
mvn test -Dtest=GoldenSnapshotTest -Dgolden.tier=small -Dgolden.update=true

# download a tier ahead of time (main class)
ch.epfl.biop.formats.in.golden.GoldenCorpus small
```

When a snapshot differs, the test prints the first difference and writes the full snapshot to
`target/golden/actual/`. To see all differences at once:

```
git diff --no-index src/test/golden/snapshots target/golden/actual
```

Other properties:

| Property | Default | Meaning |
|---|---|---|
| `golden.filter` | | only files whose name contains this text |
| `golden.download` | `true` | download missing files; if `false`, missing files are skipped |
| `golden.cache` | `~/CachedSamples` | where files are downloaded |
| `golden.corpus` | `src/test/golden/corpus.txt` | another corpus, for example of local files |
| `golden.dir` | `src/test/golden/snapshots` | another golden folder, for example outside the repository for private files |

Private or very large local files can be tested the same way: list their paths in a corpus file
of your own, and keep their golden snapshots outside the repository with `golden.corpus` and
`golden.dir`.

## Shared cache test

`SharedCacheConcurrencyTest` reads the same compressed planes from 8 readers obtained with `copy()`,
in parallel threads that reuse their buffers, and compares them with a single-threaded read. It runs
with the normal `mvn test`, in a few seconds, when `Intestine_3color_RAC.czi` is in the sample cache,
and is skipped otherwise.
