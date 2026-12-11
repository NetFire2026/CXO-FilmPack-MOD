package dev.cxo.filmpack.app

/** Q15 code -> exact float. A table beats a per-channel float divide by a
 * constant on a 48MP export, and it is bit-identical because every entry is
 * produced by the same expression the loops used inline (`code / 32767f`). */
internal val Q15_TO_FLOAT = FloatArray(32768) { it / 32767f }
