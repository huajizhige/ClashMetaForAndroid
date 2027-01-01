package com.github.kr328.clash.design

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.core.content.getSystemService
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import com.github.kr328.clash.core.model.RuleInfo
import com.github.kr328.clash.design.adapter.RuleAdapter
import com.github.kr328.clash.design.databinding.DesignRulesBinding
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RulesDesign(context: Context) : Design<RulesDesign.Request>(context) {
    sealed class Request {
        object Refresh : Request()
        data class SetDisabled(val index: Int, val disabled: Boolean) : Request()
    }

    private val binding = DesignRulesBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var allRules: List<RuleInfo> = emptyList()
    private var query: String = ""
    private var filterGeneration: Long = 0L
    private var filterJob: Job? = null
    private var cleanedUp: Boolean = false

    private val adapter = RuleAdapter(context) { item, disabled ->
        requests.trySend(Request.SetDisabled(item.index, disabled))
    }

    init {
        binding.self = this
        binding.activityBarLayout.applyFrom(context)

        binding.recyclerView.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@RulesDesign.adapter
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(8)
            recycledViewPool.setMaxRecycledViews(0, 16)
            addItemDecoration(DividerItemDecoration(context, DividerItemDecoration.VERTICAL))
            bindAppBarElevation(binding.activityBarLayout)
        }

        binding.searchInput.doAfterTextChanged {
            val next = it?.toString()?.trim().orEmpty()
            if (next == query) return@doAfterTextChanged
            query = next
            applyFilter()
        }

        val lifecycleJob = Job(coroutineContext[Job])
        lifecycleJob.invokeOnCompletion {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                cleanup()
            } else {
                Handler(Looper.getMainLooper()).post { cleanup() }
            }
        }
    }

    private fun cleanup() {
        if (cleanedUp) return
        cleanedUp = true
        filterJob?.cancel()
        filterJob = null
        allRules = emptyList()
        binding.recyclerView.adapter = null
        adapter.clear()
    }

    suspend fun patchRules(rules: List<RuleInfo>) {
        val inputs = withContext(Dispatchers.Main.immediate) {
            if (cleanedUp) return@withContext null
            allRules = rules
            val gen = ++filterGeneration
            filterJob?.cancel()
            filterJob = null
            FilterInputs(
                gen = gen,
                rules = rules,
                query = query,
                oldDisplayed = adapter.items,
            )
        } ?: return

        val (filtered, diffResult) = withContext(Dispatchers.Default) {
            val list = filterRules(inputs.rules, inputs.query)
            val diff = RuleAdapter.calculateDiff(inputs.oldDisplayed, list)
            list to diff
        }

        withContext(Dispatchers.Main.immediate) {
            if (cleanedUp || inputs.gen != filterGeneration) return@withContext
            if (adapter.items === inputs.oldDisplayed) {
                adapter.applyDiff(filtered, diffResult)
                binding.emptyView.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
            } else {
                applyFilter()
            }
        }
    }

    suspend fun rebindRule(index: Int) {
        withContext(Dispatchers.Main.immediate) {
            if (cleanedUp) return@withContext
            adapter.notifyRuleRebind(index)
        }
    }

    fun toggleSearch() {
        val visible = binding.searchInput.visibility == View.VISIBLE
        if (visible) {
            binding.searchInput.clearFocus()
            context.getSystemService<InputMethodManager>()
                ?.hideSoftInputFromWindow(binding.searchInput.windowToken, 0)
            binding.searchInput.setText("")
            binding.searchInput.visibility = View.GONE
        } else {
            binding.searchInput.visibility = View.VISIBLE
            binding.searchInput.requestFocus()
        }
    }

    fun requestRefresh() {
        requests.trySend(Request.Refresh)
    }

    private fun filterRules(rules: List<RuleInfo>, q: String): List<RuleInfo> {
        if (q.isEmpty()) return rules
        return rules.filter { r ->
            r.type.contains(q, ignoreCase = true) ||
                r.payload.contains(q, ignoreCase = true) ||
                r.proxy.contains(q, ignoreCase = true)
        }
    }

    private fun applyFilter() {
        if (cleanedUp) return
        val gen = ++filterGeneration
        filterJob?.cancel()
        val sourceRules = allRules
        val q = query
        val oldDisplayed = adapter.items

        filterJob = launch(Dispatchers.Default) {
            val filtered = filterRules(sourceRules, q)
            val diffResult = RuleAdapter.calculateDiff(oldDisplayed, filtered)
            withContext(Dispatchers.Main.immediate) {
                if (cleanedUp || gen != filterGeneration) return@withContext
                if (adapter.items === oldDisplayed) {
                    adapter.applyDiff(filtered, diffResult)
                    binding.emptyView.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
                } else {
                    applyFilter()
                }
            }
        }
    }

    private class FilterInputs(
        val gen: Long,
        val rules: List<RuleInfo>,
        val query: String,
        val oldDisplayed: List<RuleInfo>,
    )
}
