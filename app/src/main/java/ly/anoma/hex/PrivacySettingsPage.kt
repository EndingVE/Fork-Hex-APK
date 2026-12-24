package ly.anoma.hex

import android.content.Context
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ly.anoma.hex.typing.TypingPreferences

@Composable
internal fun PrivacyPage(
    aiRewrite: Boolean,
    hasAiKey: Boolean,
    aiShareEditorContext: Boolean,
    open: (Page) -> Unit,
) {
    Card {
        Entry(
            title = stringResource(
                if (aiRewrite && hasAiKey) R.string.privacy_voice_title_ai
                else R.string.privacy_voice_title_local,
            ),
            note = stringResource(
                when {
                    aiRewrite && hasAiKey && aiShareEditorContext -> R.string.privacy_voice_detail_ai_context
                    aiRewrite && hasAiKey -> R.string.privacy_voice_detail_ai_no_context
                    else -> R.string.privacy_voice_detail_local
                },
            ),
            value = "",
        )
        Rule()
        Entry(
            title = stringResource(R.string.privacy_history_title),
            note = stringResource(R.string.privacy_history_detail),
            value = "",
        )
        Rule()
        Entry(
            title = stringResource(R.string.privacy_gif_title),
            note = stringResource(R.string.privacy_gif_detail),
            value = "",
        )
        Rule()
        Entry(
            title = stringResource(R.string.privacy_kitchen_title),
            note = stringResource(R.string.privacy_kitchen_detail),
            value = "",
        )
        Rule()
        Entry(
            title = stringResource(R.string.privacy_emoji_packs_title),
            note = stringResource(R.string.privacy_emoji_packs_detail),
            value = "",
        )
        Rule()
        Entry(
            title = stringResource(R.string.privacy_ai_bar_title),
            note = stringResource(R.string.privacy_ai_bar_detail),
            value = "",
        )
        Rule()
        Entry(
            title = stringResource(R.string.privacy_learning_consolidation_title),
            note = stringResource(R.string.privacy_learning_consolidation_detail),
            value = "",
        )
    }
    Card {
        Entry(stringResource(R.string.page_policy), action = { open(Page.Policy) })
        Rule()
        Entry(stringResource(R.string.page_licences), action = { open(Page.Licences) })
    }
}

@Composable
internal fun ExperimentsPage(
    typing: TypingPreferences,
    autocorrect: Boolean,
    spatial: Boolean,
) {
    Card {
        Toggle(
            stringResource(R.string.experiments_spatial_title),
            stringResource(
                if (autocorrect) R.string.experiments_spatial_detail_on
                else R.string.experiments_spatial_detail_off,
            ),
            spatial,
            enabled = autocorrect,
        ) { typing.spatial = it }
    }
}

@Composable
internal fun AssetTextPage(context: Context, asset: String) {
    val text by produceState("", asset) {
        value = withContext(Dispatchers.IO) {
            context.assets.open(asset).bufferedReader().use { it.readText() }
        }
    }
    SelectionContainer { Label(text.trim(), size = 14, lines = Int.MAX_VALUE) }
}
