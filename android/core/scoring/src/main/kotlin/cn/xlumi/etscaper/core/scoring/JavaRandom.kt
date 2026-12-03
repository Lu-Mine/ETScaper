package cn.xlumi.etscaper.core.scoring

/**
 * 随机数源：直接复用 JVM 的 [java.util.Random]，不再自带一份实现。
 *
 * scoring.py:30-74 的 `_JavaRandom` 本身是对 `java.util.Random` 的手工复刻：
 *
 * - 48 位 LCG（`_MULTIPLIER = 0x5DEECE66D`、`_ADDEND = 0xB`、`_MASK = (1 << 48) - 1`）；
 * - 构造时 `(seed ^ _MULTIPLIER) & _MASK`，与 Java `Random(long)` 的 `initialScramble`
 *   `(seed ^ multiplier) & mask` 完全一致，因此 Python 侧没有对 seed 做额外加工，这里也不做；
 * - `next_double` 等价 `nextDouble()`，`next_int(bound)` 等价 `nextInt(bound)`（含 2 的幂分支与
 *   拒绝采样），`next_gaussian` 等价 `nextGaussian()`（含 `_have_gaussian` 缓存）。
 *
 * 结论：同一 seed 下三条取值序列与 Python 逐位相同，调用方直接 `JavaRandom(seed)` 即可。
 */
internal typealias JavaRandom = java.util.Random
