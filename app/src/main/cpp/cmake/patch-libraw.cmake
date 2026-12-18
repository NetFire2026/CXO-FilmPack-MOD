# LibRaw local modifications.
#
# Everything here runs against the build-tree copy staged by CMakeLists.txt; the
# vendored tree under vendor/libraw is never written. Adding a camera means adding
# a block here, not editing upstream.
#
# Anchors are pinned to the exact LibRaw 0.22.3 text, including its CRLF line
# endings and tab indentation — the vendored files use both. If an anchor misses,
# replace_libraw fails the configure step: a camera patch that silently stops
# applying is worse than a build error, because the resulting file still opens and
# only the colours are wrong.

include("${CMAKE_CURRENT_LIST_DIR}/libraw_patch.cmake")

# --- Canon EOS R6 Mark III --------------------------------------------------
#
# LibRaw 0.22.3 predates this body. Three independent gaps, all needed:
#
#   1. no entry in cameralist.cpp  -> open_file() refuses the CR3 outright;
#   2. no colour matrix            -> even if opened, no calibrated rendering;
#   3. ColorData subversion 66     -> it reuses the R6 Mark II's 3778-byte block
#                                     but moved to the V12 offsets. Applying V11
#                                     offsets reads the wrong fields and produces
#                                     a plausible-but-wrong image, which is worse
#                                     than refusing the file.
#
# Layout and Adobe-derived matrix: https://github.com/LibRaw/LibRaw/issues/821
# This is a sample-verified local fix, not a claim of upstream camera support.

replace_libraw(src/tables/cameralist.cpp
    "\t\"Canon EOS R6 Mark II\",\n\t\"Canon EOS R7\","
    "\t\"Canon EOS R6 Mark II\",\n\t\"Canon EOS R6 Mark III\",\n\t\"Canon EOS R7\",")

replace_libraw(src/tables/colordata.cpp
    "\t{ LIBRAW_CAMERAMAKER_Canon, \"EOS R6 Mark II\", 0, 0,\n\t  { 9539, -2795, -1224, -4175, 11998, 2458, -465, 1755,6048 } },"
    "\t{ LIBRAW_CAMERAMAKER_Canon, \"EOS R6 Mark II\", 0, 0,\n\t  { 9539, -2795, -1224, -4175, 11998, 2458, -465, 1755,6048 } },\n\t{ LIBRAW_CAMERAMAKER_Canon, \"EOS R6 Mark III\", 0, 0,\n\t  { 8309,-1786,-1095,-4851,12736,2353,-956,1911,5534 } },")

replace_libraw(src/metadata/canon.cpp
    "    case 3778: // R6 Mark II, R7, R8, R10, R50; ColorDataSubVer: 48\n      imCanon.ColorDataVer = 11;"
    "    case 3778: // R6 Mark II, R7, R8, R10, R50; ColorDataSubVer: 48; R6 Mark III: 66\n      if (imCanon.ColorDataSubVer == 66)\n      {\n        imCanon.ColorDataVer = 12;\n        AsShot_Auto_MeasuredWB(0x0069);\n        fseek(ifp, save1 + ((0x006d+0x0001) << 1), SEEK_SET);\n        Canon_WBpresets(2, 12);\n        fseek(ifp, save1 + ((0x0069+0x00d7) << 1), SEEK_SET);\n        Canon_WBCTpresets(0);\n        offsetChannelBlackLevel2 = save1 + ((0x0069+0x0116) << 1);\n        offsetChannelBlackLevel  = save1 + ((0x0069+0x0227) << 1);\n        offsetWhiteLevels        = save1 + ((0x0069+0x022b) << 1);\n        break;\n      }\n      imCanon.ColorDataVer = 11;")
