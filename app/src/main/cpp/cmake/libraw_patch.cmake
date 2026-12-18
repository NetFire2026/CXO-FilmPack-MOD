# Idempotent, fail-loud source patching for the vendored LibRaw.
#
# FilmPack keeps the full LibRaw source in vendor/, unlike RawLab which fetches a
# pinned tarball. That choice stays: offline builds and a reviewable diff matter
# more than a small tree. What is borrowed is the *discipline* — every change to
# upstream code goes through this function instead of being edited in place, so
# the set of local modifications is auditable and an upstream upgrade fails loudly
# at configure time instead of quietly losing a fix.
#
# Patching happens on a copy in ${LIBRAW_PATCH_DIR} (see CMakeLists.txt), never on
# vendor/libraw, so `git diff` on the vendored tree stays empty.
#
# Contract:
#   - `after` already present  -> skip (idempotent; re-running configure is safe)
#   - `before` missing         -> FATAL_ERROR (never a silent no-op)
function(replace_libraw relative before after)
    if(NOT DEFINED LIBRAW_PATCH_DIR)
        message(FATAL_ERROR "replace_libraw: LIBRAW_PATCH_DIR is not set")
    endif()
    set(path "${LIBRAW_PATCH_DIR}/${relative}")
    if(NOT EXISTS "${path}")
        message(FATAL_ERROR "replace_libraw: missing file ${relative} under ${LIBRAW_PATCH_DIR}")
    endif()
    file(READ "${path}" content)

    # Anchors in patch-libraw.cmake are written with LF endings. Normalise the
    # file first so a CRLF checkout of vendor/libraw cannot silently break every
    # patch. (CMake's file(WRITE) re-applies the platform newline on Windows, so
    # the staged copy may end up CRLF — harmless for the compiler; the audit trail
    # is the "LibRaw patched:" log line, not a byte-level diff of the copy.)
    string(REPLACE "\r\n" "\n" content "${content}")

    string(FIND "${content}" "${after}" already_patched)
    if(NOT already_patched EQUAL -1)
        return()
    endif()

    string(FIND "${content}" "${before}" anchor)
    if(anchor EQUAL -1)
        # The anchor drifted: upstream changed this code, so a mechanical
        # replacement would corrupt it. Re-anchor deliberately.
        message(FATAL_ERROR
            "replace_libraw: anchor not found in ${relative}.\n"
            "Upstream code changed; re-anchor the patch instead of shipping it silently.\n"
            "Anchor was:\n${before}")
    endif()

    string(REPLACE "${before}" "${after}" content "${content}")
    file(WRITE "${path}" "${content}")
    message(STATUS "LibRaw patched: ${relative}")
endfunction()
