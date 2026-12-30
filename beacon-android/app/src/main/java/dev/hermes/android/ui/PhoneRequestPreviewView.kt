package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.hermes.android.phone.PhoneRequestPreviewModel

/** A fast read of the thing the request will touch. */
@Composable internal fun PhoneRequestPreviewView(model: PhoneRequestPreviewModel, modifier: Modifier = Modifier) {
    when (model) {
        PhoneRequestPreviewModel.None -> Unit
        is PhoneRequestPreviewModel.Calendar -> Row(modifier.testTag("phone-request-target-preview"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(Modifier.size(60.dp).testTag("phone-request-calendar-date"), shape = RoundedCornerShape(BeaconCorners.Card),
                color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text(model.month, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    Text(model.day, style = MaterialTheme.typography.titleLarge)
                }
            }
            if (model.time.isNotBlank()) Text(model.time, style = MaterialTheme.typography.titleMedium)
        }
        is PhoneRequestPreviewModel.Alarm -> Row(modifier.testTag("phone-request-target-preview"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsIconTile(Icons.Rounded.Alarm, modifier = Modifier.testTag("phone-request-alarm"))
            Text(model.time, style = MaterialTheme.typography.titleMedium)
        }
        is PhoneRequestPreviewModel.Contact -> Row(modifier.testTag("phone-request-target-preview"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .testTag("phone-request-contact-avatar").clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                Text(model.initial, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            }
            Text(model.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
    }
}
