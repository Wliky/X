import { defineConfig } from 'vitepress'

const REPO = 'https://github.com/Wliky/X'
const SITE = 'https://wliky.github.io/X/'

export default defineConfig({
  lang: 'zh-CN',
  title: 'X',
  description: 'X 模块 —— 基于 LSPosed 的微信 / QQ 本地增强模块，微信 49 项、QQ 6 项功能，随宿主版本适配',

  // 站点发布地址为 https://<owner>.github.io/X/，base 必须与仓库名一致（区分大小写）
  base: '/X/',

  head: [
    ['link', { rel: 'icon', type: 'image/png', href: '/X/logo.png' }],
    ['link', { rel: 'apple-touch-icon', href: '/X/logo.png' }],
    ['meta', { name: 'theme-color', content: '#4f7cff' }],
    ['meta', { name: 'theme-color', content: '#0d0f14', media: '(prefers-color-scheme: dark)' }],
    ['meta', { name: 'author', content: 'Wliky' }],
    ['meta', { name: 'keywords', content: 'LSPosed, Xposed, 微信模块, QQ模块, 防撤回, 去广告' }],
    ['meta', { property: 'og:type', content: 'website' }],
    ['meta', { property: 'og:site_name', content: 'X 模块' }],
    ['meta', { property: 'og:title', content: 'X 模块 · 微信 / QQ 增强' }],
    [
      'meta',
      {
        property: 'og:description',
        content: '基于 LSPosed 的微信与 QQ 增强模块，提供聊天、朋友圈、小程序与 AI 等 55 项功能。'
      }
    ],
    ['meta', { property: 'og:image', content: `${SITE}logo.webp` }],
    ['meta', { property: 'og:url', content: SITE }],
    ['meta', { name: 'twitter:card', content: 'summary_large_image' }]
  ],

  // 展示每页最后更新时间（工作流里 checkout 需 fetch-depth: 0）
  lastUpdated: true,

  markdown: {
    lineNumbers: false,
    image: { lazyLoading: true }
  },

  themeConfig: {
    // 去底后的原版图形，透明背景，深色模式由样式反色成白色
    logo: '/logo.png',
    siteTitle: 'X 模块',

    nav: [
      { text: '快速开始', link: '/guide/install' },
      { text: '功能', link: '/guide/features' },
      { text: '版本适配', link: '/guide/compat' },
      { text: '常见问题', link: '/guide/faq' },
      { text: '更新日志', link: '/changelog' }
    ],

    sidebar: {
      '/guide/': [
        {
          text: '使用文档',
          items: [
            { text: '安装与启用', link: '/guide/install' },
            { text: '功能清单', link: '/guide/features' },
            { text: '版本适配', link: '/guide/compat' },
            { text: '常见问题', link: '/guide/faq' }
          ]
        },
        {
          text: '其它',
          items: [{ text: '更新日志', link: '/changelog' }]
        }
      ]
    },

    socialLinks: [{ icon: 'github', link: REPO }],

    editLink: {
      pattern: `${REPO}/edit/main/site/docs/:path`,
      text: '在 GitHub 上编辑此页'
    },

    lastUpdated: {
      text: '最后更新',
      formatOptions: { dateStyle: 'medium', timeStyle: 'short' }
    },

    search: {
      provider: 'local',
      options: {
        translations: {
          button: { buttonText: '搜索文档', buttonAriaLabel: '搜索文档' },
          modal: {
            noResultsText: '没有找到相关内容',
            resetButtonTitle: '清除查询条件',
            footer: { selectText: '选择', navigateText: '切换', closeText: '关闭' }
          }
        }
      }
    },

    outline: { level: [2, 3], label: '本页目录' },
    docFooter: { prev: '上一篇', next: '下一篇' },
    darkModeSwitchLabel: '外观',
    lightModeSwitchTitle: '切换到浅色模式',
    darkModeSwitchTitle: '切换到深色模式',
    sidebarMenuLabel: '菜单',
    returnToTopLabel: '回到顶部',
    externalLinkIcon: true,

    footer: {
      message: '仅供学习与技术研究 · 使用前请阅读安装页的风险说明',
      copyright: '© 2026 X · 基于 LSPosed'
    }
  }
})
