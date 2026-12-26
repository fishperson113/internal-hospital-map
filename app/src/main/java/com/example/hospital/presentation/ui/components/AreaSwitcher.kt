package com.example.hospital.presentation.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apartment
import androidx.compose.material.icons.filled.Park
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.hospital.domain.model.Floor
import com.example.hospital.presentation.util.AppLanguage
import com.example.hospital.presentation.util.HospitalLocalization
import com.example.ui.theme.MapBluePrimary
import com.example.ui.theme.MapInk

/** Preview a separate coordinate frame. The courtyard is never a landing in the stack. */
@Composable
fun AreaSwitcher(floors: List<Floor>, current: Floor?, lang: AppLanguage, select: (Int?) -> Unit) {
    val yard = floors.firstOrNull { it.isOutdoor } ?: return
    val outside = current?.isOutdoor == true
    val preview = if (outside) floors.lastOrNull { !it.isOutdoor && !it.isTodo } ?: return else yard
    val l = HospitalLocalization
    val green = Color(0xFF00785E)
    val accent = if (outside) MapBluePrimary else green
    Surface(color = Color.White, shape = RoundedCornerShape(14.dp), shadowElevation = 2.dp) {
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                Text(if (outside) l.t(lang, "Sân ngoài trời", "Courtyard")
                     else l.t(lang, "Tháp B · Trong nhà", "Tower B · Indoors"),
                     color = if (outside) green else MapInk, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(if (outside) l.t(lang, "Chưa khảo sát lối vào tháp", "Entrance not surveyed")
                     else current?.let { l.getFloorLabel(it.level, lang) } ?: l.t(lang, "Tầng 1 và tầng hầm", "Ground floor and basement"),
                     color = MapInk, fontSize = 12.sp)
            }
            Surface(onClick = { select(if (outside) null else yard.level) },
                color = if (outside) Color(0xFFE9F2FF) else Color(0xFFE8F7F0),
                shape = RoundedCornerShape(11.dp), modifier = Modifier.testTag("map_area_switch")) {
                Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (preview.frame.size == 4) Canvas(Modifier.size(40.dp,32.dp)) {
                        val (x,y,u,v) = preview.frame
                        val scale = minOf(size.width / (u-x),size.height / (v-y))
                        preview.rooms.forEach { r ->
                            drawRect(accent.copy(alpha = 0.68f),
                                Offset((r.boundsLeft-x)*scale,(v-r.boundsTop-r.boundsHeight)*scale),
                                Size(r.boundsWidth*scale,r.boundsHeight*scale))
                        }
                    }
                    Icon(if (outside) Icons.Default.Apartment else Icons.Default.Park, null,
                         Modifier.size(16.dp), tint = accent)
                    Text(if (outside) l.t(lang, "Tháp B · 3D", "Tower B · 3D") else l.t(lang, "Sân ngoài trời", "Courtyard"),
                         color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
