# Regenerates demo12.mps.gz beside this file. Not run by the build.
#
#   julia --startup-file=no generate.jl <empty-environment-dir>
#
# TIMES.jl is GPL-3.0 and is used here as a tool only, installed into the
# environment named on the command line: none of its code is in this repository.
# It downloads TIMES v4.9.7 and TIMES_Demo itself, both pinned by hash in its
# own Artifacts.toml.
using Pkg
Pkg.activate(ARGS[1])
Pkg.add(url="https://github.com/esma-ie/TIMESjl", rev="68171a8654db255e632f5563e5de7c0de849549c")
Pkg.add(name="JuMP", version="1.32.1")
using TIMES, JuMP
here = @__DIR__
work = mktempdir()
r = run_model(joinpath(TIMES.times_demo_dir(), "demo12.run"); out=joinpath(work, "demo12_out"))
r.ok || error("demo12 did not solve: $(r.status)")
println("HiGHS objective: ", repr(r.objective))
mps = joinpath(work, "demo12.mps")
write_to_file(r.model.model, mps)
run(pipeline(`gzip -9 -n -c $mps`, stdout=joinpath(here, "demo12.mps.gz")))
