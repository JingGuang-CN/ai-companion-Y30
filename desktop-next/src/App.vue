<script setup>
import { computed, defineAsyncComponent } from 'vue'
import { InfoBar, NavigationView, ProgressRing } from './ui'
import { createDesktop } from './composables/desktop'
import { t } from './i18n'
import PluginSlot from './components/PluginSlot.vue'
import ChatPage from './pages/ChatPage.vue'

const MemoryPage = defineAsyncComponent(() => import('./pages/MemoryPage.vue'))
const PromptsPage = defineAsyncComponent(() => import('./pages/PromptsPage.vue'))
const VoicePage = defineAsyncComponent(() => import('./pages/VoicePage.vue'))
const ApiPage = defineAsyncComponent(() => import('./pages/ApiPage.vue'))
const ThemePage = defineAsyncComponent(() => import('./pages/ThemePage.vue'))
const PluginsPage = defineAsyncComponent(() => import('./pages/PluginsPage.vue'))
const AboutPage = defineAsyncComponent(() => import('./pages/AboutPage.vue'))

const { status, error, loading, page, running, plugins } = createDesktop()
const runtimeLabel = computed(() =>
  status.value
    ? t('app.connected', { running: running.value, total: plugins.value.length })
    : t('app.connecting'),
)
const navigation = (entries) =>
  entries.map(([tag, icon]) => ({
    Tag: tag,
    Icon: icon,
    Content: t('nav.' + tag),
    'AutomationProperties.Name': t('nav.' + tag),
  }))
const items = computed(() =>
  navigation([
    ['chat', '\uE8BD'],
    ['memory', '\uE8F1'],
    ['prompts', '\uE8A5'],
    ['voice', '\uE767'],
  ]),
)
const footer = computed(() =>
  navigation([
    ['api', '\uE713'],
    ['theme', '\uE790'],
    ['plugins', '\uE74C'],
    ['about', '\uE946'],
  ]),
)
const selected = computed(() =>
  [...items.value, ...footer.value].find((item) => item.Tag === page.value),
)
const pages = {
  chat: ChatPage,
  memory: MemoryPage,
  prompts: PromptsPage,
  voice: VoicePage,
  api: ApiPage,
  theme: ThemePage,
  plugins: PluginsPage,
  about: AboutPage,
}
</script>

<template>
  <div class="app-container">
    <NavigationView
      class="desktop-navigation"
      :PaneTitle="t('app.workspace')"
      PaneDisplayMode="Auto"
      :OpenPaneLength="228"
      :MenuItems="items"
      :FooterMenuItems="footer"
      :SelectedItem="selected"
      :IsSettingsVisible="false"
      IsBackButtonVisible="Collapsed"
      @update:SelectedItem="
        (item) => {
          if (item?.Tag) page = item.Tag
        }
      "
    >
      <NavigationView.PaneCustomContent
        ><div class="nav-intro">
          <span class="eyebrow">{{ t('app.personalSpace') }}</span>
          <p>{{ t('app.greeting') }}</p>
        </div>
        <PluginSlot target="sidebar.top"
      /></NavigationView.PaneCustomContent>
      <NavigationView.PaneFooter
        ><div class="runtime-status" role="status" :aria-label="runtimeLabel" :title="runtimeLabel">
          <span class="status-dot" :class="{ connected: status }" aria-hidden="true"></span
          ><span class="runtime-status-text">{{ runtimeLabel }}</span>
        </div></NavigationView.PaneFooter
      >
      <div class="workspace" :data-page="page">
        <div class="page-header">
          <div>
            <div class="eyebrow">YoruPrism / {{ page.toUpperCase() }}</div>
            <h1>{{ selected?.Content }}</h1>
            <p>{{ t('sub.' + page) }}</p>
          </div>
          <div class="header-trailing">
            <PluginSlot target="workspace.header" /><span
              class="badge"
              :class="status?.llm?.mode === 'deepseek' ? 'on' : ''"
              ><span class="status-dot"></span
              >{{ t(status?.llm?.mode === 'deepseek' ? 'common.online' : 'common.offline') }}</span
            >
          </div>
        </div>
        <InfoBar
          v-if="error"
          class="global-error"
          Severity="Error"
          :Title="t('app.failed')"
          :Message="error"
          :IsOpen="true"
          :IsClosable="true"
          @CloseButtonClick="error = ''"
        />
        <div v-if="loading" class="loading-state">
          <ProgressRing :IsActive="true" /><span>{{ t('app.loading') }}</span>
        </div>
        <component :is="pages[page]" v-else :key="page" />
      </div>
    </NavigationView>
  </div>
</template>
