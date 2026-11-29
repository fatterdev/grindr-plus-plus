package dev.fatter.gpp.manager.settings

data class SwitchSetting(
    override val id: String,
    override val title: String,
    val description: String? = null,
    val isChecked: Boolean,
    val onCheckedChange: (Boolean) -> Unit,
) : Setting(id, title)

sealed class Setting(open val id: String, open val title: String)

data class TextSetting(
    override val id: String,
    override val title: String,
    val description: String? = null,
    val value: String,
    val onValueChange: (String) -> Unit,
    val keyboardType: KeyboardType = KeyboardType.Text,
    val validator: ((String) -> String?)? = null,
) : Setting(id, title)

data class ButtonAction(
    val name: String,
    val action: () -> Unit
)

data class TextSettingWithButtons(
    override val id: String,
    override val title: String,
    val description: String? = null,
    val value: String,
    val onValueChange: (String) -> Unit,
    val keyboardType: KeyboardType = KeyboardType.Text,
    val validator: ((String) -> String?)? = null,
    val buttons: List<ButtonAction> = emptyList()
) : Setting(id, title)

data class ButtonSetting(
    override val id: String,
    override val title: String,
    val label: String = "Open",
    val onClick: () -> Unit,
) : Setting(id, title)

/**
 * Read-only status row. Used for capability/engine status that has no user
 * control (e.g. the kernel >=5 requirement of the PairIP runtime patch engine).
 * The UI must reflect the runtime; do not use this for cosmetic toggles.
 */
data class InfoSetting(
    override val id: String,
    override val title: String,
    val description: String,
    val status: String? = null,
) : Setting(id, title)

data class SettingGroup(
    val id: String,
    val title: String,
    val settings: List<Setting>,
)

enum class KeyboardType {
    Text, Number, Email, Password, Phone
}