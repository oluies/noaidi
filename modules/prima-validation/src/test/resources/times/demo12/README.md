# TIMES_Demo demo12, as an LP

`demo12.mps.gz` is the linear program of the IEA-ETSAP TIMES demonstration model
demo12: 3,233 rows, 4,485 columns, 18,375 nonzeros. `TimesDemo12Suite` solves it
with Prima through presolve and checks the answer against the reference below.

## Licence and attribution

The model data is **TIMES_Demo**, Copyright (C) 2000-2023 IEA Energy Technology
Systems Analysis Programme (ETSAP), licensed under the
[Creative Commons Attribution 4.0 International Public License](https://creativecommons.org/licenses/by/4.0/)
(CC BY 4.0), from <https://github.com/etsap-TIMES/TIMES_Demo> at commit
`962db8603aa00850b8581e6374b4f0559c47dd52`. It is provided without warranty.

**Changes:** the dataset's demo12 scenario was compiled, preprocessed and
generated into a linear program by TIMES.jl, and that LP was written as free-format
MPS by JuMP and compressed with gzip. Row and column names are TIMES's own.

TIMES.jl (<https://github.com/esma-ie/TIMESjl>, GPL-3.0) and the TIMES model
generator it translates (<https://github.com/etsap-TIMES/TIMES_model>, GPL-3.0)
were used as tools to produce the file. No code from either is in this repository.
`generate.jl` here is this repository's own script.

## Provenance

| | |
| --- | --- |
| TIMES.jl | `68171a8654db255e632f5563e5de7c0de849549c` (main, 3 Dec 2026) |
| TIMES model generator | v4.9.7, `etsap-TIMES/TIMES_model` @ `7064680430fe6e42ef3a29a1472ad54a0f8ee68f`, pinned by TIMES.jl |
| TIMES_Demo | `962db8603aa00850b8581e6374b4f0559c47dd52`, pinned by TIMES.jl |
| JuMP | 1.32.1 |
| Julia | 1.12.6 |
| Uncompressed MPS | 2,609,038 bytes, SHA-256 prefix `2a2bcb9c75098fdc` |

To regenerate it, run `julia --startup-file=no generate.jl <empty-dir>` from this
directory.

## Reference answer

The optimal objective is **23,960,685.737007916**:
- HiGHS reached it inside TIMES.jl when this file was generated.
- TIMES.jl's README reports that it agrees with GAMS/CPLEX running the original
  TIMES code to within 4e-15 (relative).
