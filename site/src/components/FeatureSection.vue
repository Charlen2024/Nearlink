<script setup lang="ts">
defineProps<{
  features: Array<{ number: string; title: string; description: string; symbol: string }>
}>()
</script>

<template>
  <section class="features section" id="features">
    <div class="section-heading">
      <p class="eyebrow">用起来很简单</p>
      <h2>把设备间的小事，<br />放在一个地方。</h2>
      <p class="section-intro">Nearlink 围绕日常互传设计：设备容易辨认，收到的内容有去处，文件状态看得见。</p>
    </div>
    <div class="feature-list">
      <article v-for="feature in features" :key="feature.number" class="feature-row">
        <span class="feature-number">{{ feature.number }}</span>
        <div><h3>{{ feature.title }}</h3><p>{{ feature.description }}</p></div>
        <span class="feature-symbol" aria-hidden="true">{{ feature.symbol }}</span>
      </article>
    </div>
    <div class="feature-animation" aria-label="消息与文件可在附近设备间双向传输">
      <div class="feature-animation-copy">
        <p class="eyebrow">就在同一局域网</p>
        <h3>消息和文件，<br />两边都能发起。</h3>
        <p>手机、平板和电脑彼此直连。发送与接收，由你当下使用的设备决定。</p>
      </div>
      <div class="feature-animation-visual" role="img" aria-label="手机与电脑之间，消息和文件沿局域网双向传送">
        <svg viewBox="0 0 720 190" fill="none" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">
          <defs>
            <path id="feature-route-out" d="M116 95H604" />
            <path id="feature-route-back" d="M604 108H116" />
          </defs>
          <path class="feature-route" d="M116 95H604" />
          <path class="feature-route feature-route-return" d="M604 108H116" />
          <circle class="feature-packet" r="7"><animateMotion dur="3.4s" repeatCount="indefinite"><mpath href="#feature-route-out" /></animateMotion></circle>
          <circle class="feature-packet feature-packet-small" r="5"><animateMotion dur="3.4s" begin="-1.3s" repeatCount="indefinite"><mpath href="#feature-route-back" /></animateMotion></circle>
          <circle class="feature-packet feature-packet-small" r="4"><animateMotion dur="3.4s" begin="-2.4s" repeatCount="indefinite"><mpath href="#feature-route-out" /></animateMotion></circle>
          <g class="feature-phone" transform="translate(45 43)">
            <rect x="1.5" y="1.5" width="44" height="91" rx="11" />
            <path d="M17 9h13M20 84h7" />
            <rect x="7" y="17" width="33" height="59" rx="3" />
          </g>
          <g class="feature-computer" transform="translate(625 48)">
            <rect x="1.5" y="1.5" width="78" height="51" rx="5" />
            <path d="M29 62h23M34 53v9M47 53v9" />
            <rect x="7" y="7" width="67" height="39" rx="2" />
          </g>
          <g class="feature-message" transform="translate(306 47)">
            <rect x="1" y="1" width="52" height="42" rx="12" />
            <path d="M15 15h24M15 22h17M15 29h20" />
          </g>
          <g class="feature-file" transform="translate(365 99)">
            <rect x="1" y="1" width="44" height="38" rx="11" />
            <path d="M17 10h9l6 6v13H17zM26 10v7h6M20 22h9M20 26h9" />
          </g>
          <text x="67" y="157" text-anchor="middle">手机</text>
          <text x="666" y="157" text-anchor="middle">电脑</text>
          <text x="360" y="177" text-anchor="middle">消息与文件 · 双向直传</text>
        </svg>
      </div>
    </div>
  </section>
</template>
