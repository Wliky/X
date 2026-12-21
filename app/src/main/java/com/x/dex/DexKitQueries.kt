package com.x.dex

import com.x.core.XLog
import com.x.rule.AnchorRule
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.BatchFindClassUsingStrings
import org.luckypray.dexkit.query.BatchFindMethodUsingStrings
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.MethodData

/** 批量字符串候选与类内方法查询。 */
internal class DexKitQueries(
        private val openBridge: () -> DexKitBridge,
        private val pendingRules: () -> List<AnchorRule>,
        private val onQuery: (String, Long, Int) -> Unit = { _, _, _ -> }
) {
    private var prepared = false
    private val methodSeeds = HashMap<DexStringSeed, List<MethodData>>()
    private val classSeeds = HashMap<DexStringSeed, List<ClassData>>()

    fun methods(rule: AnchorRule): List<MethodData> = timed(rule.id) {
        prepare(rule)
        val classes = if (rule.classStrings.isNotEmpty() || rule.classShape != null) classesOf(rule) else null
        if (classes != null && classes.isEmpty()) return@timed emptyList()
        val methods = if (rule.strings.isNotEmpty()) methodsFor(rule) else null
        if (methods != null && methods.isEmpty()) return@timed emptyList()
        val owners = classes?.mapTo(HashSet()) { it.name }
        val candidates = when {
            methods == null -> null
            owners == null -> methods
            else -> methods.filter { it.className in owners }
        }
        if (candidates != null && candidates.isEmpty()) return@timed emptyList()
        // 候选已按字符串种子收窄，其余条件都能在索引数据上核对时不再进引擎。
        if (candidates != null && MethodFacts.filterable(rule)) {
            val filtered = candidates.asSequence()
                    .filter {
                        MethodFacts.matches(rule, it.methodName, it.paramCount, it.paramTypeNames,
                                it.returnTypeName, it.descriptor, it.accessFlags)
                    }
                    .filter { inPackage(rule, it.className) }
                    .distinctBy { it.descriptor }
                    .toList()
            return@timed filtered
        }
        val query = FindMethod().matcher(DexKitMatchers.method(rule, candidates != null && rule.strings.size == 1))
        if (candidates != null) {
            query.searchInMethod(candidates)
        } else if (classes != null) query.searchInClass(classes)
        scopePackage(rule)?.let { query.searchPackages(it) }
        openBridge().findMethod(query).filter { inPackage(rule, it.className) }
                .distinctBy { it.descriptor }
    }

    fun classNames(rule: AnchorRule): List<String> {
        if (hasMethodSide(rule)) return methods(rule).map { it.className }.distinct()
        if (rule.classStrings.isEmpty() && rule.classShape == null) return emptyList()
        return timed(rule.id) {
            prepare(rule)
            classesOf(rule).map { it.name }.filter { inPackage(rule, it) }.distinct()
        }
    }

    /** 是否存在方法侧条件，有则先按方法查类。 */
    private fun hasMethodSide(rule: AnchorRule): Boolean =
            rule.strings.isNotEmpty() || rule.invokes.isNotEmpty() || rule.usingFields.isNotEmpty() ||
                    rule.anyOf.isNotEmpty() || rule.methodName != null || rule.paramCount != null ||
                    rule.paramTypes != null || rule.returnType != null ||
                    rule.methodShape?.isEmpty() == false

    private fun prepare(requested: AnchorRule) {
        if (prepared) return
        prepared = true
        val plan = DexKitQueryPlan(pendingRules() + requested)
        val bridge = openBridge()
        if (plan.classes.isNotEmpty()) {
            attempt("batch_classes") {
                timed("batch_classes") {
                    val query = BatchFindClassUsingStrings()
                    plan.classes.forEach { (seed, key) -> query.addSearchGroup(key, seed.strings) }
                    val found = bridge.batchFindClassUsingStrings(query)
                    plan.classes.forEach { (seed, key) -> classSeeds[seed] = found[key].orEmpty() }
                    found.values.flatten()
                }
            }
        }
        if (plan.methods.isNotEmpty()) {
            attempt("batch_methods") {
                timed("batch_methods") {
                    val query = BatchFindMethodUsingStrings()
                    plan.methods.forEach { (seed, key) ->
                        query.addSearchGroup(key, seed.strings,
                                if (seed.exact) StringMatchType.Equals else StringMatchType.Contains)
                    }
                    val found = bridge.batchFindMethodUsingStrings(query)
                    plan.methods.forEach { (seed, key) -> methodSeeds[seed] = found[key].orEmpty() }
                    found.values.flatten()
                }
            }
        }
    }

    /** 批量预取失败后该轮仍可逐规则查询，不把一次异常扩大到所有锚点。 */
    private fun <T> attempt(id: String, block: () -> List<T>): List<T> =
            try {
                block()
            } catch (unavailable: AnchorEngineUnavailableException) {
                throw unavailable
            } catch (t: Throwable) {
                XLog.w("X/Dex", "DexKit 批量查询 $id 失败，改用逐规则查询: ${t.message}")
                emptyList()
            }

    private fun classesOf(rule: AnchorRule): List<ClassData> =
            if (rule.classShape == null) classesFor(rule.classStrings)
            else openBridge().findClass(FindClass().matcher(DexKitMatchers.clazz(rule)))

    private fun classesFor(strings: List<String>): List<ClassData> {
        val seed = DexStringSeed.of(strings)
        return classSeeds.getOrPut(seed) {
            openBridge().findClass(FindClass().matcher(ClassMatcher().usingStrings(*strings.toTypedArray())))
        }
    }

    private fun methodsFor(rule: AnchorRule): List<MethodData> {
        val seed = DexStringSeed.of(rule.strings, rule.exactStrings)
        return methodSeeds.getOrPut(seed) {
            val matcher = MethodMatcher()
            if (rule.exactStrings) matcher.usingEqStrings(*rule.strings.toTypedArray())
            else matcher.usingStrings(*rule.strings.toTypedArray())
            openBridge().findMethod(FindMethod().matcher(matcher))
        }
    }

    private fun scopePackage(rule: AnchorRule): String? = rule.packagePrefix
            ?.takeIf { it.endsWith('/') }
            ?.removePrefix("L")?.removeSuffix("/")?.replace('/', '.')

    private fun inPackage(rule: AnchorRule, owner: String): Boolean =
            rule.packagePrefix?.let { ("L" + owner.replace('.', '/') + ";").startsWith(it) } ?: true

    private inline fun <T> timed(id: String, query: () -> List<T>): List<T> {
        val started = System.nanoTime()
        val result = query()
        onQuery(id, (System.nanoTime() - started) / 1_000_000L, result.size)
        return result
    }

    fun clear() {
        methodSeeds.clear()
        classSeeds.clear()
    }
}
