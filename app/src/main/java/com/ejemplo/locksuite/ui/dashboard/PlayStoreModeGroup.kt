package com.ejemplo.locksuite.ui.dashboard

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ejemplo.locksuite.mdm.PlayStoreCatalog
import com.ejemplo.locksuite.mdm.PlayStoreManager
import com.ejemplo.locksuite.mdm.StoreCategoryCatalog
import com.ejemplo.locksuite.ui.playstore.PlayStoreText
import com.ejemplo.locksuite.ui.theme.LockSuiteExpandableGroupCard
import com.ejemplo.locksuite.ui.theme.lockSuiteColors
import com.ejemplo.locksuite.util.FirebaseDeviceSync
import com.ejemplo.locksuite.util.LocaleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Grupo "Tienda Play" de la pestaña Políticas del propio celular (29/10/2026, B.101),
 * más el panel colapsable de categorías rápidas de 1 toque (StoreCategoryCatalog).
 */
@Composable
fun PlayStoreModeGroup(refreshKey: Int, onChanged: () -> Unit) {
    val context = LocalContext.current
    val lang = LocaleManager.getLang()
    val ls = lockSuiteColors()
    val scope = rememberCoroutineScope()
    val current = remember(refreshKey) { PlayStoreManager.mode(context) }
    var busyCategory by remember { mutableStateOf<String?>(null) }
    var categoriesExpanded by remember { mutableStateOf(false) }

    val options = listOf(
        Triple(PlayStoreCatalog.MODE_CLOSED, PlayStoreText.Key.MODE_CLOSED, PlayStoreText.Key.MODE_CLOSED_DETAIL),
        Triple(PlayStoreCatalog.MODE_KOSHER, PlayStoreText.Key.MODE_KOSHER, PlayStoreText.Key.MODE_KOSHER_DETAIL),
        Triple(PlayStoreCatalog.MODE_WORK, PlayStoreText.Key.MODE_WORK, PlayStoreText.Key.MODE_WORK_DETAIL),
        Triple(PlayStoreCatalog.MODE_LITE, PlayStoreText.Key.MODE_LITE, PlayStoreText.Key.MODE_LITE_DETAIL)
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PolicyGroupCard(title = PlayStoreText.t(PlayStoreText.Key.TITLE, lang)) {
            Text(
                text = PlayStoreText.t(PlayStoreText.Key.POLICY_HINT, lang),
                color = ls.muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                options.forEach { option ->
                    val mode = option.first
                    val selected = mode == current
                    val choose: () -> Unit = {
                        if (!selected) {
                            PlayStoreManager.setMode(context, mode)
                            onChanged()
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) ls.accSoft else androidx.compose.ui.graphics.Color.Transparent)
                            .clickable { choose() }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = { choose() },
                            colors = RadioButtonDefaults.colors(
                                selectedColor = ls.acc,
                                unselectedColor = ls.muted
                            )
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = PlayStoreText.t(option.second, lang),
                                color = if (selected) ls.accText else ls.ink,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = PlayStoreText.t(option.third, lang),
                                color = if (selected) ls.accText.copy(alpha = 0.85f) else ls.muted,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        }

        val catTitle = when (lang) {
            "he" -> "קטגוריות מהירות (לחיצה אחת)"
            "en" -> "Quick categories (one tap)"
            else -> "Categorías rápidas (1 toque)"
        }
        val catSubtitle = when (lang) {
            "he" -> "הפעל או כבה קבוצות שלמות של אפליקציות בחנות"
            "en" -> "Enable or disable entire app groups in the store"
            else -> "Habilitá o deshabilitá grupos enteros de apps en la tienda (incluye Argentina)"
        }
        val globalApps = remember(refreshKey) { PlayStoreManager.globalApps(context) }
        val activeCategories = remember(globalApps) {
            StoreCategoryCatalog.StoreCategory.entries.mapNotNull { cat ->
                val count = StoreCategoryCatalog.packagesInCategory(cat, globalApps).size
                if (count > 0) cat to count else null
            }
        }

        val activeCategoriesCount = remember(activeCategories) { activeCategories.size }

        LockSuiteExpandableGroupCard(
            title = catTitle,
            icon = Icons.Rounded.Apps,
            iconTint = ls.acc,
            activeCount = activeCategoriesCount,
            totalCount = StoreCategoryCatalog.StoreCategory.entries.size,
            subtitle = catSubtitle,
            expanded = categoriesExpanded,
            onToggle = { categoriesExpanded = !categoriesExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                activeCategories.forEachIndexed { idx, (cat, count) ->
                    val label = when (lang) {
                        "he" -> cat.labelHe
                        "en" -> cat.labelEn
                        else -> cat.labelEs
                    }
                    val isBusy = busyCategory == cat.id
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = label,
                                color = ls.ink,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "$count apps",
                                color = ls.muted,
                                fontSize = 11.sp
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(
                                enabled = !isBusy,
                                onClick = {
                                    busyCategory = cat.id
                                    scope.launch {
                                        val changed = withContext(Dispatchers.IO) {
                                            PlayStoreManager.setCategoryEnabled(context, cat, true)
                                        }
                                        FirebaseDeviceSync.requestSync(context)
                                        busyCategory = null
                                        Toast.makeText(
                                            context,
                                            if (changed > 0) "$label: $changed apps habilitadas."
                                            else "$label ya estaba habilitada.",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        onChanged()
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = ls.acc, contentColor = ls.onAcc),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (lang == "he") "הפעל" else if (lang == "en") "Enable" else "Activar",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            OutlinedButton(
                                enabled = !isBusy,
                                onClick = {
                                    busyCategory = cat.id
                                    scope.launch {
                                        val changed = withContext(Dispatchers.IO) {
                                            PlayStoreManager.setCategoryEnabled(context, cat, false)
                                        }
                                        FirebaseDeviceSync.requestSync(context)
                                        busyCategory = null
                                        Toast.makeText(
                                            context,
                                            if (changed > 0) "$label: $changed apps deshabilitadas."
                                            else "$label ya estaba deshabilitada.",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        onChanged()
                                    }
                                },
                                border = BorderStroke(1.dp, ls.lineStrong),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (lang == "he") "כבה" else if (lang == "en") "Disable" else "Quitar",
                                    color = ls.ink,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                    if (idx < activeCategories.lastIndex) {
                        HorizontalDivider(color = ls.line, thickness = 0.5.dp)
                    }
                }
            }
        }
    }
}
