package com.kitsunescan.feature.idcard

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kitsunescan.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CardTemplateTabs(current: CardType, enabled: Boolean, select: (CardType) -> Unit) {
    SecondaryScrollableTabRow(selectedTabIndex = current.ordinal, edgePadding = 8.dp,
        minTabWidth = 52.dp, modifier = Modifier.testTag("card-tabs")) {
        CardType.entries.forEach { type ->
            Tab(selected = type == current, onClick = { select(type) }, enabled = enabled,
                modifier = Modifier.testTag("card-type-" + type.name),
                text = { Text(stringResource(type.label)) })
        }
    }
}

@Composable
internal fun CustomCardFields(custom: CustomCard, enabled: Boolean, change: (CustomCard) -> Unit) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.card_layout_mode), style = MaterialTheme.typography.titleSmall)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf(false, true).forEachIndexed { index, double ->
                SegmentedButton(selected = custom.doubleSided == double, enabled = enabled,
                    onClick = { change(custom.copy(doubleSided = double)) },
                    shape = SegmentedButtonDefaults.itemShape(index, 2),
                    modifier = Modifier.testTag(if (double) "card-double" else "card-single")) {
                    Text(stringResource(if (double) R.string.card_double else R.string.card_single))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            for (isWidth in listOf(true, false)) {
                if (!isWidth) IconButton(enabled = enabled && custom.valid, onClick = { change(custom.swap()) },
                    modifier = Modifier.testTag("card-swap-size")) {
                    Icon(painterResource(R.drawable.ic_card_swap), stringResource(R.string.card_swap_dimensions),
                        modifier = Modifier.rotate(90f))
                }
                OutlinedTextField(value = if (isWidth) custom.width else custom.height,
                    onValueChange = { change(custom.edit(isWidth, it)) }, enabled = enabled, singleLine = true,
                    label = { Text(stringResource(if (isWidth) R.string.card_width else R.string.card_height)) },
                    suffix = { Text(stringResource(R.string.card_mm)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal,
                        imeAction = if (isWidth) ImeAction.Next else ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus(); keyboard?.hide() }),
                    modifier = Modifier.weight(1f).testTag(if (isWidth) "card-width" else "card-height"))
            }
        }
        // A PDF or printer still receives the exact millimetres; only the PNG raster is sampled.
        if (custom.valid && minOf(custom.lastValid.width, custom.lastValid.height) < 25.4 / CARD_DPI) {
            Text(stringResource(R.string.card_subpixel_png), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("card-subpixel-png"))
        }
    }
}
