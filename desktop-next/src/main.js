import { createApp } from 'vue'
import { installControls } from './ui'
import 'winuionweb/style.css'
import App from './App.vue'
import './app.css'
import { controlI18n } from './i18n'

const app = createApp(App)
installControls(app, controlI18n)
app.mount('#root')
