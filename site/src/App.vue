<script setup lang="ts">
import { ref } from 'vue'
import SiteHeader from './components/SiteHeader.vue'
import HeroSection from './components/HeroSection.vue'
import FeatureSection from './components/FeatureSection.vue'
import TransferSection from './components/TransferSection.vue'
import DownloadSection from './components/DownloadSection.vue'
import SiteFooter from './components/SiteFooter.vue'
import GetPage from './components/GetPage.vue'

const pathParts = window.location.pathname.split('/').filter(Boolean)
const isGetPage = pathParts[1] === 'get' || pathParts[1] === 'download'
const showAnnouncement = ref(true)

const features = [
  {
    number: '01',
    title: '附近设备，一眼认清',
    description: '自动发现同一局域网内的 Nearlink 设备。通过配对申请确认连接，还可以给设备设置自己的名称。',
    symbol: '⌕',
  },
  {
    number: '02',
    title: '手机、电脑，双向互传',
    description: '手机到电脑、电脑到电脑、手机到手机，都可以在设备间发送消息和文件；发送方向不受设备类型限制。',
    symbol: '▤',
  },
  {
    number: '03',
    title: '消息、图片和文件，清楚好找',
    description: '会话分别呈现消息与文件，图片可以预览和涂鸦，文字消息可以复制，收到的文件也能选择后批量保存。',
    symbol: '▧',
  },
  {
    number: '04',
    title: '大文件传输，断了也能接着来',
    description: '分块写入并记录接收进度，网络中断后按已确认位置续传；完成后校验文件大小与 SHA-256，降低传输损坏风险。',
    symbol: '↻',
  },
  {
    number: '05',
    title: 'Windows 上，拖进来或右键发送',
    description: '把文件拖到传输会话即可发送；也可以在资源管理器中选择文件，通过 Nearlink 右键菜单发给已连接设备。',
    symbol: '↗',
  },
]

</script>

<template>
  <a class="skip-link" href="#main">跳到主要内容</a>
  <Transition name="announcement">
    <aside v-if="showAnnouncement" class="announcement">
      <p>手机、平板和电脑，连在同一局域网就能直接互传。<a href="/nearlink/#how-it-works">了解 Nearlink &gt;&gt;</a></p>
      <button type="button" aria-label="关闭公告" @click="showAnnouncement = false">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="m6 6 12 12M18 6 6 18" /></svg>
      </button>
    </aside>
  </Transition>
  <SiteHeader />
  <main v-if="isGetPage" id="main">
    <GetPage />
  </main>
  <main v-else id="main">
    <HeroSection />
    <div class="capability-bar" aria-label="Nearlink 特点">
      <div v-for="(item, index) in ['多设备同时连接', '消息与文件分开展示', '图片即时预览', 'Windows 与 Android']" :key="item">
        <span class="capability-mark">{{ String(index + 1).padStart(2, '0') }}</span><span>{{ item }}</span>
      </div>
    </div>
    <FeatureSection :features="features" />
    <TransferSection />
    <DownloadSection />
  </main>
  <SiteFooter />
</template>
