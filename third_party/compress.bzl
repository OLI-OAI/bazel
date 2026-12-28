"""Build one patched TAR reader into the pinned Commons Compress library."""

load("@rules_java//java:defs.bzl", "JavaInfo", "java_common")

_TOOLCHAIN = "@bazel_tools//tools/jdk:toolchain_type"
_MavenDeps = provider(fields = ["deps"])

# Keep the original jvm_import dependencies, including private Commons IO.
def _import_deps_impl(target, ctx):
    return [_MavenDeps(deps = [dep[JavaInfo] for dep in ctx.rule.attr.deps])]

_import_deps = aspect(implementation = _import_deps_impl)

def _compress_jar_impl(ctx):
    tc = ctx.toolchains[_TOOLCHAIN].java
    original = ctx.attr.upstream
    jar = ctx.file.upstream
    if jar.basename not in ["commons-compress-1.26.1.jar", "processed_commons-compress-1.26.1.jar"]:
        fail("Recheck the TAR backport against " + jar.basename)
    deps = original[_MavenDeps].deps
    overlay = ctx.actions.declare_file("tar-patch.jar")
    java_common.compile(
        ctx,
        source_files = [ctx.file.src],
        output = overlay,
        deps = [original[JavaInfo]] + deps,
        java_toolchain = tc,
    )

    # SingleJar keeps the first copy of each class. Do not expose the patch
    # or the unmodified jar on either the compile or runtime classpath.
    out = ctx.actions.declare_file("commons-compress-patched.jar")
    args = ctx.actions.args()
    args.add_all(["--normalize", "--exclude_build_data", "--output", out])
    args.add_all("--sources", [overlay, jar])
    ctx.actions.run(
        executable = tc.single_jar,
        arguments = [args],
        inputs = [overlay, jar],
        outputs = [out],
        toolchain = _TOOLCHAIN,
    )
    return [
        DefaultInfo(files = depset([out])),
        JavaInfo(output_jar = out, compile_jar = out, deps = deps),
    ]

compress_jar = rule(
    implementation = _compress_jar_impl,
    attrs = {
        "src": attr.label(allow_single_file = [".java"], mandatory = True),
        "upstream": attr.label(allow_single_file = [".jar"], aspects = [_import_deps], mandatory = True),
    },
    toolchains = [_TOOLCHAIN],
    fragments = ["java"],
)
