# 用分页控件学 Vue 组件

从一个只有两枚按钮的组件开始。假设合成文件有 21 条，每页 10 条，当前第 2 页。你应该能在读完 [PaginationControls.vue](../../frontend/src/components/PaginationControls.vue) 后预测用户点击下一页时发生的每一步。

## 在一个文件里分清脚本和模板

`script setup` 中声明的数据和方法可供模板使用。`template` 描述数据变化时界面应该呈现什么。有的文件还带 `style scoped`，用于限制特定样式生效的范围。分页控件复用全局样式，因此这里只有前两块。

```ts
const props = defineProps<{ page: number; size: number; total: number; busy?: boolean }>()
defineEmits<{ change: [page: number] }>()
const last = computed(() => Math.max(1, Math.ceil(props.total / props.size)))
```

第一行列出父页面传入的属性。前三个必填，`busy` 可省略。第二行声明组件能发出 `change` 事件，携带一个数字。第三行根据总数和每页条数计算末页，除法得 2.1，向上取整到 3，再保证结果至少为 1。这个公式依赖每页条数为正。

`computed` 适合表达“已有数据能推算出什么”。父页面给出新总数后，读取 `last` 就能得到相应结果。若另存一份末页数字，每次筛选、换页和刷新都需要记得更新它。详见 [Vue 计算属性](https://cn.vuejs.org/guide/essentials/computed)。

## 从模板反推事件去向

下一页按钮使用 `:disabled="busy || page >= last"`。冒号让右边作为表达式求值。网络读取期间或到达末页时禁用。`@click` 监听点击，`$emit('change', page + 1)` 把数字 3 通知给父组件。

到 [EmployeeFiles.vue](../../frontend/src/components/EmployeeFiles.vue#L389) 搜索 `@change="findFiles"`，可以确认真正的查询由父页面发起。另一个分页控件将同类事件交给 `findRequests`。这种分工让控件无需知道文件和申请各自的接口地址。可复习 [Vue 组件事件](https://cn.vuejs.org/guide/components/events)。

## 状态、推导和副作用

再看 [LiveWorkspace.vue](../../frontend/src/components/LiveWorkspace.vue#L44) 的菜单搜索。`ref('')` 保存输入，在脚本中通过 `.value` 修改，模板里的顶层引用会自动解包。`computed` 根据菜单数量判断是否显示搜索框。`watch` 在搜索框消失时清掉旧词，避免下次打开仍有看不见的过滤条件。

读任何组件都可以先圈出这三类代码。输入的文字属于可变状态，过滤后的结果适合计算，清除旧值属于变化后执行的动作。延伸阅读 [响应式基础](https://cn.vuejs.org/guide/essentials/reactivity-fundamentals)和[侦听器](https://cn.vuejs.org/guide/essentials/watchers)。

回到最初的二十一条记录，末页范围提示的起点是前两页总数加一，终点取当前页上界与总数的较小值。于是页面应显示第二十一条到第二十一条。这个小例子可以检查你有没有把从一开始的页码与从零开始的数组下标混为一谈。

> 自测：总数从 21 变成 0，为什么计算出的末页仍是 1，页面却不会出现“第 1 页”的翻页按钮？

> 答案：Math.max 给末页保留最小值 1，模板另外用 total > size 控制整组按钮。零条数据只显示“共 0 条”，计算规则和显示条件各有职责。
