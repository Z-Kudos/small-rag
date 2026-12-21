<script setup>
import { computed } from 'vue'
import { marked } from 'marked'
import DOMPurify from 'dompurify'

const props = defineProps({
  source: { type: String, default: '' },
})

marked.setOptions({ gfm: true, breaks: true })

// 渲染引擎用成熟库（marked），HTML 一律经 DOMPurify 白名单清洗后再插入。
const html = computed(() => DOMPurify.sanitize(marked.parse(props.source || '')))
</script>

<template>
  <!-- eslint-disable-next-line vue/no-v-html -- html 已经 DOMPurify 清洗 -->
  <div class="markdown" v-html="html" />
</template>
