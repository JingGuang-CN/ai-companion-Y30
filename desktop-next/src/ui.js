// 按需载入用户提供的组件源码，避免将整个 Gallery 控件集装入桌面首屏。
import Button from 'winuionweb/components/Button.vue'
import ComboBox from 'winuionweb/components/ComboBox.vue'
import ContentDialog from 'winuionweb/components/ContentDialog.vue'
import FontIcon from 'winuionweb/components/FontIcon.vue'
import InfoBar from 'winuionweb/components/InfoBar.vue'
import NavigationView from 'winuionweb/components/NavigationView.vue'
import PasswordBox from 'winuionweb/components/PasswordBox.vue'
import ProgressRing from 'winuionweb/components/ProgressRing.vue'
import SettingsCard from 'winuionweb/components/SettingsCard.vue'
import Slider from 'winuionweb/components/Slider.vue'
import SymbolIcon from 'winuionweb/components/SymbolIcon.vue'
import TextBox from 'winuionweb/components/TextBox.vue'
import ToggleSwitch from 'winuionweb/components/ToggleSwitch.vue'
import TextBlock from 'winuionweb/components/TextBlock.vue'
import { installPointerInput } from 'winuionweb/components/pointerInput'
import { installDefaultContextMenu } from 'winuionweb/components/defaultContextMenu'
import { i18nKey } from 'winuionweb/components/i18n/index'

export {
  Button,
  ComboBox,
  ContentDialog,
  FontIcon,
  InfoBar,
  NavigationView,
  PasswordBox,
  ProgressRing,
  SettingsCard,
  Slider,
  SymbolIcon,
  TextBox,
  ToggleSwitch,
}

export function installControls(app, i18n) {
  installPointerInput()
  installDefaultContextMenu()
  app.provide(i18nKey, i18n)
  for (const [name, component] of Object.entries({
    Button,
    ComboBox,
    ContentDialog,
    FontIcon,
    InfoBar,
    NavigationView,
    PasswordBox,
    ProgressRing,
    SettingsCard,
    Slider,
    SymbolIcon,
    TextBox,
    ToggleSwitch,
    TextBlock,
  }))
    app.component(name, component)
}
