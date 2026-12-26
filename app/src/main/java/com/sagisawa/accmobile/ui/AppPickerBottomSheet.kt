package com.sagisawa.accmobile.ui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.textfield.TextInputEditText
import com.sagisawa.accmobile.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Searchable bottom sheet displaying installed apps with icons, package names,
 * version strings, and recommended/split badges.
 */
object AppPickerBottomSheet {

    fun show(
        context: Context,
        scope: CoroutineScope,
        items: List<InstalledAppItem>,
        onSelected: (InstalledAppItem) -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_app_picker, null)
        dialog.setContentView(view)

        val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        if (bottomSheet != null) {
            bottomSheet.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            val targetHeight = (context.resources.displayMetrics.heightPixels * 0.82f).toInt()
            bottomSheet.layoutParams.height = targetHeight
            BottomSheetBehavior.from(bottomSheet).apply {
                peekHeight = targetHeight
                state = BottomSheetBehavior.STATE_EXPANDED
                skipCollapsed = true
            }
        }

        val tvCount = view.findViewById<TextView>(R.id.tvAppCount)
        val chipRecommended = view.findViewById<Chip>(R.id.chipRecommended)
        val etSearch = view.findViewById<TextInputEditText>(R.id.etSearchApp)
        val rvApps = view.findViewById<RecyclerView>(R.id.rvApps)
        val tvEmpty = view.findViewById<TextView>(R.id.tvEmptyApps)

        val iconCache = LruCache<String, Drawable>(80)
        val pm = context.packageManager

        val adapter = InstalledAppAdapter(
            pm = pm,
            scope = scope,
            iconCache = iconCache,
            onClick = { item ->
                dialog.dismiss()
                onSelected(item)
            }
        )

        rvApps.layoutManager = LinearLayoutManager(context)
        rvApps.adapter = adapter

        fun applyFilter() {
            val filtered = InstalledAppFilter.filterAndSort(
                items = items,
                query = etSearch.text?.toString().orEmpty(),
                recommendedOnly = chipRecommended.isChecked
            )
            adapter.submit(filtered)
            tvCount.text = if (filtered.size == items.size) {
                context.getString(R.string.picker_count_all, items.size)
            } else {
                context.getString(R.string.picker_count_filtered, filtered.size, items.size)
            }
            tvEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
            rvApps.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = applyFilter()
            override fun afterTextChanged(s: Editable?) = Unit
        })

        chipRecommended.setOnCheckedChangeListener { _, _ -> applyFilter() }

        applyFilter()
        dialog.show()
    }

    private class InstalledAppAdapter(
        private val pm: PackageManager,
        private val scope: CoroutineScope,
        private val iconCache: LruCache<String, Drawable>,
        private val onClick: (InstalledAppItem) -> Unit
    ) : RecyclerView.Adapter<InstalledAppAdapter.Holder>() {

        private var data: List<InstalledAppItem> = emptyList()

        fun submit(newData: List<InstalledAppItem>) {
            data = newData
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val itemView = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_installed_app, parent, false)
            return Holder(itemView)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = data[position]
            holder.bind(item, pm, scope, iconCache, onClick)
        }

        override fun onViewRecycled(holder: Holder) {
            super.onViewRecycled(holder)
            holder.cancelIconLoad()
        }

        override fun getItemCount(): Int = data.size

        class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val ivIcon: ImageView = itemView.findViewById(R.id.ivAppIcon)
            private val tvName: TextView = itemView.findViewById(R.id.tvAppName)
            private val tvPkg: TextView = itemView.findViewById(R.id.tvPackageName)
            private val tvVer: TextView = itemView.findViewById(R.id.tvAppVersion)
            private val tvRecommended: TextView = itemView.findViewById(R.id.tvBadgeRecommended)
            private val tvSplit: TextView = itemView.findViewById(R.id.tvBadgeSplit)
            private var iconJob: Job? = null

            fun cancelIconLoad() {
                iconJob?.cancel()
                iconJob = null
            }

            fun bind(
                item: InstalledAppItem,
                pm: PackageManager,
                scope: CoroutineScope,
                iconCache: LruCache<String, Drawable>,
                onClick: (InstalledAppItem) -> Unit
            ) {
                cancelIconLoad()
                tvName.text = item.label
                tvPkg.text = item.packageName
                tvVer.text = if (item.versionName.isNotEmpty()) {
                    itemView.context.getString(R.string.version_tag, item.versionName)
                } else {
                    ""
                }
                tvRecommended.visibility = if (item.isRecommended) View.VISIBLE else View.GONE
                tvSplit.visibility = if (item.isSplit) View.VISIBLE else View.GONE

                val cached = iconCache.get(item.packageName)
                if (cached != null) {
                    ivIcon.setImageDrawable(cached)
                } else {
                    ivIcon.setImageResource(android.R.drawable.sym_def_app_icon)
                    val boundPkg = item.packageName
                    iconJob = scope.launch {
                        val loaded = withContext(Dispatchers.IO) {
                            runCatching { pm.getApplicationIcon(boundPkg) }.getOrNull()
                        }
                        if (loaded != null) {
                            iconCache.put(boundPkg, loaded)
                            if (tvPkg.text.toString() == boundPkg) {
                                ivIcon.setImageDrawable(loaded)
                            }
                        }
                    }
                }

                itemView.setOnClickListener { onClick(item) }
            }
        }
    }
}
