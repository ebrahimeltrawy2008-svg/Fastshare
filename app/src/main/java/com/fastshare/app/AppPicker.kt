package com.fastshare.app

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale

/** An installed app: its display name and the APK file(s) on disk (several when it is a split app). */
data class AppEntry(
    val pkg: String,
    val label: String,
    val versionName: String,
    val files: List<File>,
    val size: Long
) {
    val isSplit: Boolean get() = files.size > 1
}

/** A searchable multi-select list of the apps installed by the user. */
object AppPicker {

    fun show(activity: AppCompatActivity, onSend: (List<AppEntry>) -> Unit) {
        val pm = activity.packageManager
        val view = activity.layoutInflater.inflate(R.layout.dialog_apps, null)
        val search = view.findViewById<EditText>(R.id.appSearch)
        val list = view.findViewById<ListView>(R.id.appList)
        val loading = view.findViewById<View>(R.id.appLoading)

        val all = ArrayList<AppEntry>()
        val shown = ArrayList<AppEntry>()
        val selected = LinkedHashSet<String>()
        val icons = HashMap<String, Drawable?>()
        var dialog: AlertDialog? = null

        fun updateButton() {
            val b = dialog?.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
            b.text = if (selected.isEmpty()) "Send" else "Send (${selected.size})"
            b.isEnabled = selected.isNotEmpty()
        }

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = shown.size
            override fun getItem(position: Int): Any = shown[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = convertView
                    ?: LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
                val e = shown[position]
                val icon = icons.getOrPut(e.pkg) {
                    try {
                        pm.getApplicationIcon(e.pkg)
                    } catch (_: Exception) {
                        null
                    }
                }
                v.findViewById<ImageView>(R.id.appIcon).setImageDrawable(icon)
                v.findViewById<TextView>(R.id.appName).text = e.label
                val ver = if (e.versionName.isNotEmpty()) "v${e.versionName} • " else ""
                val kind = if (e.isSplit) " • bundle" else ""
                v.findViewById<TextView>(R.id.appInfo).text = ver + formatSize(e.size) + kind
                v.findViewById<CheckBox>(R.id.appCheck).isChecked = e.pkg in selected
                return v
            }
        }
        list.adapter = adapter

        fun filter(q: String) {
            val s = q.trim().lowercase(Locale.getDefault())
            shown.clear()
            shown.addAll(
                if (s.isEmpty()) all else all.filter { it.label.lowercase(Locale.getDefault()).contains(s) }
            )
            adapter.notifyDataSetChanged()
        }

        list.setOnItemClickListener { _, _, position, _ ->
            val pkg = shown[position].pkg
            if (!selected.remove(pkg)) selected.add(pkg)
            adapter.notifyDataSetChanged()
            updateButton()
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                filter(s?.toString().orEmpty())
            }
        })

        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Send apps")
            .setView(view)
            .setPositiveButton("Send") { _, _ -> onSend(all.filter { it.pkg in selected }) }
            .setNegativeButton("Cancel", null)
            .show()
        updateButton()

        // Reading every app's details can take a moment, so do it off the UI thread.
        Thread {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val seen = HashSet<String>()
            val result = ArrayList<AppEntry>()
            @Suppress("DEPRECATION")
            val resolved = pm.queryIntentActivities(launcher, 0)
            for (ri in resolved) {
                val ai = ri.activityInfo?.applicationInfo ?: continue
                if (!seen.add(ai.packageName)) continue
                val userApp = (ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                    (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                if (!userApp) continue
                val files = ArrayList<File>()
                files.add(File(ai.sourceDir))
                ai.splitSourceDirs?.forEach { files.add(File(it)) }
                if (files.any { !it.exists() }) continue
                val ver = try {
                    pm.getPackageInfo(ai.packageName, 0).versionName ?: ""
                } catch (_: Exception) {
                    ""
                }
                var total = 0L
                for (f in files) total += f.length()
                result.add(AppEntry(ai.packageName, ai.loadLabel(pm).toString(), ver, files, total))
            }
            result.sortBy { it.label.lowercase(Locale.getDefault()) }
            activity.runOnUiThread {
                all.addAll(result)
                filter(search.text.toString())
                loading.visibility = View.GONE
            }
        }.start()
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1) String.format(Locale.US, "%.1f MB", mb)
        else String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }
}
