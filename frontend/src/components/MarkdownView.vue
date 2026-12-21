<script setup>
import { computed } from 'vue'
import { renderMarkdown } from '../markdown'

const props = defineProps({
  source: { type: String, default: '' },
})

// html 只来自 renderMarkdown（已 DOMPurify 清洗）
const html = computed(() => renderMarkdown(props.source))
</script>

<template>
  <!-- eslint-disable-next-line vue/no-v-html -- html 由 renderMarkdown 经 DOMPurify 清洗 -->
  <div class="markdown" v-html="html" />
</template>
