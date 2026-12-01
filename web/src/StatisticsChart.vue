<script setup lang="ts">
import { computed } from 'vue';
const props = defineProps<{ counts: unknown }>();
const bars = computed(() => {
  const counts = (
    props.counts && typeof props.counts === 'object' ? props.counts : {}
  ) as Record<string, unknown>;
  return [
    ['PURCHASE', '采购'],
    ['TRAVEL', '差旅'],
    ['REIMBURSEMENT', '报销'],
    ['CUSTOM', '自定义'],
  ].map(([key, label]) => {
    const raw = String(counts[key!] ?? '0');
    const count = Number(raw);
    return {
      label,
      raw,
      value: Number.isFinite(count) && count > 0 ? count : 0,
    };
  });
});
const scale = computed(() =>
  Math.max(1, ...bars.value.map((bar) => bar.value)),
);
</script>
<template>
  <figure>
    <svg
      viewBox="0 0 520 250"
      role="img"
      aria-labelledby="statistics-chart-title statistics-chart-description"
      style="width: min(100%, 640px); background: #fff"
    >
      <title id="statistics-chart-title">已提交申请按业务类型数量柱图</title>
      <desc id="statistics-chart-description">
        横轴采购、差旅、报销、自定义；纵轴申请数量。无数据时保留零基线坐标。精确数字见图下文字。
      </desc>
      <line x1="55" y1="205" x2="505" y2="205" stroke="#38485c" />
      <line x1="55" y1="35" x2="55" y2="205" stroke="#38485c" />
      <text x="8" y="24" font-size="14">数量</text>
      <text x="34" y="210" font-size="13">0</text>
      <g v-for="(bar, index) in bars" :key="bar.label">
        <rect
          :x="90 + index * 105"
          :y="205 - (bar.value / scale) * 150"
          width="52"
          :height="(bar.value / scale) * 150"
          fill="#2867b2"
        />
        <text
          :x="116 + index * 105"
          :y="195 - (bar.value / scale) * 150"
          text-anchor="middle"
          font-size="13"
        >
          {{ bar.raw }}
        </text>
        <text
          :x="116 + index * 105"
          y="230"
          text-anchor="middle"
          font-size="14"
        >
          {{ bar.label }}
        </text>
      </g>
    </svg>
    <figcaption>
      数量文字摘要：
      <span v-for="bar in bars" :key="bar.label">
        {{ bar.label }} {{ bar.raw }}；
      </span>
      金额分列显示，不叠加为支出。
    </figcaption>
  </figure>
</template>
