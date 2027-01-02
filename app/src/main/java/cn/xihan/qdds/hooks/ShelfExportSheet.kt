package cn.xihan.qdds.hooks

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import cn.xihan.qdds.hooks.ShelfExportHook.ShelfBook
import de.robv.android.xposed.XposedHelpers

/**
 * 书单选择面板：一张列表，勾选后点「导出」。
 * 本地未缓存或部分缓存的书籍由导出流程先调用起点官方下载队列补齐缺失章节，再导出为 TXT。
 */
internal class ShelfExportSheet(
    private val activity: Activity,
    private val shelf: List<ShelfBook>,
    private val onExport: (List<ShelfBook>, Boolean) -> Unit
) {
    private val ui = ShelfExportDialog(activity)
    private val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    private val paper = ui.themeColor("ahp")?.takeIf { Color.alpha(it) == 255 }
        ?: if (night) 0xff202124.toInt() else Color.WHITE
    private val dark = Color.luminance(paper) < 0.5f
    private val ink = ui.themeColor("ai7") ?: if (dark) Color.WHITE else 0xff191919.toInt()
    private val muted = if (dark) 0xffb0b0b6.toInt() else 0xff76767c.toInt()
    private val soft = if (dark) 0xff303135.toInt() else 0xfff5f5f7.toInt()
    private val accent = 0xffe5353e.toInt()
    private val action = if (dark) 0xffff7079.toInt() else accent
    private val selected = mutableSetOf<Long>().apply { shelf.singleOrNull()?.let { add(it.bookId) } }
    private var visible = shelf
    private val empty = text("", 14, muted).apply { gravity = Gravity.CENTER }
    private val count = text("", 13, muted)
    private val toggle = text("全选", 14, action)
    private val export = text("导出", 16, Color.WHITE)
    private val search = EditText(activity)
    private val list = ListView(activity)
    private val adapter = BookAdapter()
    private val covers = CachedCovers(activity)

    private fun dp(value: Int) = ui.dp(value)

    private fun text(value: String, size: Int, color: Int = ink) = TextView(activity).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun row() = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), 0, dp(20), 0)
    }

    private val wifiOnly = Switch(activity).apply {
        text = "缓存缺失章节时仅用 Wi-Fi"
        isChecked = true
        textSize = 15f
        setTextColor(ink)
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(accent, 0xffa8a8ac.toInt())
        )
        setPadding(dp(20), 0, dp(20), 0)
    }

    fun show() {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val radius = dp(22).toFloat()
            background = GradientDrawable().apply {
                setColor(paper)
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
            }
            isFocusableInTouchMode = true
            addView(View(activity).apply { background = rounded(0x33888888, 2) },
                LinearLayout.LayoutParams(dp(34), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(10)
                })
        }
        val dialog = createDialog(root)
        val title = text("导出书籍", 16).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(FrameLayout(activity).apply {
            addView(title, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT, Gravity.CENTER))
            addView(text("×", 25, muted).apply {
                gravity = Gravity.CENTER
                contentDescription = "关闭"
                setOnClickListener { dialog.dismiss() }
            }, FrameLayout.LayoutParams(dp(48), MATCH_PARENT, Gravity.END).apply { marginEnd = dp(6) })
        }, MATCH_PARENT, dp(52))
        addSearch(root)
        root.addView(row().apply {
            addView(count, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            toggle.gravity = Gravity.CENTER_VERTICAL or Gravity.END
            toggle.minWidth = dp(54)
            addView(toggle, WRAP_CONTENT, MATCH_PARENT)
        }, MATCH_PARENT, dp(44))
        root.addView(FrameLayout(activity).apply {
            addView(empty, MATCH_PARENT, MATCH_PARENT)
            addView(list, MATCH_PARENT, MATCH_PARENT)
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        list.divider = null
        list.emptyView = empty
        list.adapter = adapter
        list.setOnItemClickListener { _, _, index, _ ->
            val id = visible[index].bookId
            if (!selected.add(id)) selected.remove(id)
            refresh()
        }
        toggle.setOnClickListener {
            val clear = visible.all { it.bookId in selected }
            for (book in visible) {
                if (clear) selected.remove(book.bookId) else selected.add(book.bookId)
            }
            refresh()
        }
        root.addView(wifiOnly, MATCH_PARENT, dp(48))
        export.apply {
            gravity = Gravity.CENTER
            background = rounded(accent, 24)
            setTypeface(typeface, Typeface.BOLD)
            setOnClickListener {
                val chosen = shelf.filter { it.bookId in selected }
                if (chosen.isEmpty()) return@setOnClickListener
                dialog.dismiss()
                onExport(chosen, wifiOnly.isChecked)
            }
        }
        root.addView(export, LinearLayout.LayoutParams(MATCH_PARENT, dp(46)).apply {
            setMargins(dp(20), dp(6), dp(20), dp(18))
        })
        filterBooks()
        root.requestFocus()
        dialog.show()
    }

    private fun createDialog(root: LinearLayout): Dialog {
        val height = (activity.window.decorView.height.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.heightPixels).let { available ->
            if (available < dp(540)) available else (available * 0.82f).toInt()
        }
        // 从宿主加载 Material，避免使用模块自己的资源 ID。
        val dialog = runCatching {
            val type = activity.classLoader.loadClass("com.google.android.material.bottomsheet.BottomSheetDialog")
            val sheet = XposedHelpers.newInstance(type, activity) as Dialog
            sheet.setContentView(root, ViewGroup.LayoutParams(MATCH_PARENT, height))
            (root.parent as View).background = null
            val behavior = XposedHelpers.callMethod(sheet, "getBehavior")
            XposedHelpers.callMethod(behavior, "setPeekHeight", height)
            XposedHelpers.callMethod(behavior, "setSkipCollapsed", true)
            XposedHelpers.callMethod(behavior, "setState", 3) // STATE_EXPANDED
            sheet
        }.getOrElse {
            (root.parent as? ViewGroup)?.removeView(root)
            Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar).apply {
                requestWindowFeature(Window.FEATURE_NO_TITLE)
                setContentView(root)
                window?.apply {
                    setGravity(Gravity.BOTTOM)
                    setLayout(MATCH_PARENT, height)
                    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    setDimAmount(0.45f)
                    addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    setWindowAnimations(android.R.style.Animation_InputMethod)
                }
            }
        }
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        return dialog
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
    }

    private fun addSearch(root: LinearLayout) {
        val field = row().apply {
            setPadding(dp(12), 0, 0, 0)
            background = rounded(soft, 11)
        }
        val clear = text("×", 21, muted).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            contentDescription = "清除搜索"
            setOnClickListener { search.text.clear() }
        }
        search.apply {
            background = null
            setPadding(0, 0, 0, 0)
            hint = "搜索书名或作者"
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 14f
            setSingleLine()
            val icon = activity.getDrawable(android.R.drawable.ic_menu_search)?.mutate()
            icon?.setTint(muted)
            icon?.setBounds(0, 0, dp(19), dp(19))
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    filterBooks()
                }
            })
        }
        field.addView(search, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        field.addView(clear, dp(42), MATCH_PARENT)
        root.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, dp(40)).apply {
            setMargins(dp(18), 0, dp(18), 0)
        })
    }

    private fun filterBooks() {
        val query = search.text.toString().trim()
        visible = if (query.isEmpty()) shelf else shelf.filter {
            it.name.contains(query, true) || it.author.contains(query, true)
        }
        empty.text = if (shelf.isEmpty()) "书架为空" else "没有匹配的书籍"
        refresh()
        list.setSelection(0)
    }

    private fun refresh() {
        val total = selected.size
        count.text = "已选 $total / ${shelf.size} 本"
        val filtered = visible !== shelf
        toggle.visibility = if (visible.isEmpty()) View.GONE else View.VISIBLE
        toggle.text = (if (visible.all { it.bookId in selected }) "清空" else "全选") +
            if (filtered) "搜索结果" else ""
        export.text = if (total > 0) "导出 $total 本" else "导出"
        export.isEnabled = total > 0
        export.alpha = if (total > 0) 1f else 0.4f
        adapter.notifyDataSetChanged()
    }

    private inner class BookAdapter : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = getItem(position).bookId
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = convertView?.tag as? BookRow ?: BookRow()
            holder.bind(getItem(position))
            return holder.view
        }
    }

    private inner class BookRow {
        val view = row()
        private val cover = ImageView(activity)
        private val initial = text("", 18, muted)
        private val name = text("", 15)
        private val details = text("", 12, muted)
        private val check = text("✓", 14, Color.WHITE)
        private var boundId: Long? = null

        init {
            view.tag = this
            view.setPadding(dp(20), dp(9), dp(20), dp(9))
            view.addView(FrameLayout(activity).apply {
                background = rounded(soft, 4)
                clipToOutline = true
                initial.gravity = Gravity.CENTER
                addView(initial, MATCH_PARENT, MATCH_PARENT)
                cover.scaleType = ImageView.ScaleType.CENTER_CROP
                addView(cover, MATCH_PARENT, MATCH_PARENT)
            }, dp(37), dp(50))
            view.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), 0, dp(12), 0)
                name.setTypeface(name.typeface, Typeface.BOLD)
                addView(name, MATCH_PARENT, WRAP_CONTENT)
                details.setPadding(0, dp(3), 0, 0)
                addView(details, MATCH_PARENT, WRAP_CONTENT)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            check.gravity = Gravity.CENTER
            check.includeFontPadding = false
            view.addView(check, dp(21), dp(21))
        }

        fun bind(book: ShelfBook) {
            if (boundId != book.bookId) {
                boundId = book.bookId
                initial.text = book.name.take(1)
                covers.load(cover, book.bookId)
                name.text = book.name
                val byline = if (book.author.isBlank()) "" else "${book.author} · "
                val status = when {
                    book.cachedCount == 0 -> "未缓存 · 导出前先缓存"
                    book.chapterCount > book.cachedCount ->
                        "部分缓存 ${book.cachedCount}/${book.chapterCount} 章"
                    else -> "缓存约 ${book.cachedCount} 章"
                }
                details.text = byline + status
            }
            val checked = book.bookId in selected
            check.text = if (checked) "✓" else ""
            check.contentDescription = if (checked) "已选中" else "未选中"
            check.background = rounded(if (checked) accent else Color.TRANSPARENT, 11).apply {
                if (!checked) setStroke(dp(1), muted)
            }
        }
    }

    /**
     * 复用起点的封面地址和 YWImageLoader 加载链路（书架网格普通文字书同款 e(bookId, 300) 规格），
     * 命中起点已缓存的原图数据可直接本地出图，未命中则由起点正常走缓存/网络加载，失败保留首字占位。
     */
    private class CachedCovers(private val activity: Activity) {
        private val loader = activity.classLoader
        private val glide = XposedHelpers.findClassIfExists("com.bumptech.glide.Glide", loader)
        private val urls = runCatching {
            val type = loader.loadClass("com.qd.ui.component.util.judian")
            XposedHelpers.getStaticObjectField(type, "search")
        }.getOrNull()

        private val strategyType = XposedHelpers.findClassIfExists(
            "com.yuewen.component.imageloader.strategy.YWImageStrategy", loader
        )
        private val strategyInstance = strategyType?.let {
            runCatching { XposedHelpers.getStaticObjectField(it, "INSTANCE") }.getOrNull()
        }
        private val configType = XposedHelpers.findClassIfExists(
            "com.yuewen.component.imageloader.RequestOptionsConfig\$RequestConfig", loader
        )
        private val loadMethod = runCatching {
            strategyType?.getMethod(
                "loadImage",
                View::class.java,
                Any::class.java,
                loader.loadClass("com.yuewen.component.imageloader.strategy.cihai"),
                loader.loadClass("yg.a"),
                loader.loadClass("com.yuewen.component.imageloader.RequestOptionsConfig\$RequestConfig")
            )
        }.getOrNull()

        fun load(view: ImageView, id: Long) {
            if (glide != null) {
                runCatching {
                    val manager = XposedHelpers.callStaticMethod(glide, "with", activity)
                    XposedHelpers.callMethod(manager, "clear", view)
                }
            }
            view.setImageDrawable(null)
            if (urls == null) return
            val coverUrl = runCatching {
                XposedHelpers.callMethod(urls, "e", id, 300) as String
            }.getOrNull().orEmpty()
            if (coverUrl.isBlank()) return

            val loadedByQd = runCatching {
                val method = loadMethod ?: return@runCatching false
                val instance = strategyInstance ?: return@runCatching false
                val config = (configType ?: return@runCatching false)
                    .getDeclaredConstructor().newInstance()
                method.invoke(instance, view, coverUrl, null, null, config)
                true
            }.getOrDefault(false)
            if (loadedByQd) return

            // 起点加载器不可用时退回普通 Glide 加载（不限于缓存），仍失败则清空 ImageView 露出底层首字。
            if (glide != null) {
                runCatching {
                    val manager = XposedHelpers.callStaticMethod(glide, "with", activity)
                    val request = XposedHelpers.callMethod(manager, "load", coverUrl)
                    XposedHelpers.callMethod(request, "into", view)
                }.onFailure { view.setImageDrawable(null) }
            }
        }
    }
}
