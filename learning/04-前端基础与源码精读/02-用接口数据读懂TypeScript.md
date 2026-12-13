# 用接口数据读懂 TypeScript

打开 [api/workflow.ts](../../frontend/src/api/workflow.ts)，先不看网络请求。试着说清楚用户、档案、文件和分页四种数据分别长什么样。这样进入组件时，每个点号后面可读哪些字段就有依据了。

## 从两个字段读到一个账号

```ts
export interface User { id: string; name: string }
export interface Profile extends User { email: string; roleCodes: string[]; roleNames: string[]; permissions: string[]; menus: string[] }
```

`export` 允许其他模块导入声明。`interface` 描述对象应具备的字段，冒号右边写字段类型。`extends User` 表示 `Profile` 已经具备 `id` 和 `name`，同时增加邮箱、角色、权限和菜单。`string[]` 表示元素为字符串的数组。

把它和同文件的 `FileView` 比较。文件所有者 `owner` 的类型是 `User`，因此可以写 `file.owner.name`，却不能据此假定服务端给了所有者的邮箱。文件的 `permissions` 属于这一份文件，`Profile.permissions` 描述账号操作能力。字段同名，使用位置决定含义。

## 缺省、空值和有限选项

[配置](../../frontend/tsconfig.json)启用了严格检查。实际读代码时，优先分辨下面三种写法。

| 源码中的声明 | 表达的约定 | 页面应考虑的情况 |
| --- | --- | --- |
| `approvalDefaultDays?: number` | 属性可能缺失 | 旧服务没返回天数时保留默认提示 |
| `AccessRequest.fileName` | 有此属性，值可以为空 | 申请记录仍可凭编号追踪 |
| `SharePermission` | 只允许预览或下载两种代码 | 选择器应使用约定的英文值 |

`fileName: string | null` 中的竖线表示“或”，属性的值可以是字符串，也可以是空值。还有一种简短的写法 `keyof typeof securityLevelNames`，先取得映射对象的类型，再取所有键，得到可选的密级代码。这样标签与类型共用同一份定义。

## 泛型让一套分页结构服务多个列表

```ts
export interface Page<T> { items: T[]; page: number; size: number; total: number }
```

把 `T` 当作等待填入的具体类型。`Page<FileView>` 每项是文件，`Page<AccessRequest>` 每项是申请。两者都能向分页控件传递页码、大小和总数，但只有申请才有 `decidedAt`。

最后找 `api<T>()` 的 `as Promise<T>`。这句给类型检查器提供承诺，网络数据仍要在运行时核实。例如 [LiveWorkspace.loadAccess](../../frontend/src/components/LiveWorkspace.vue#L106) 会检查菜单和角色名是否真为数组。可对照 [TypeScript 类型断言](https://www.typescriptlang.org/docs/handbook/2/everyday-types.html#type-assertions)复习。

可以做一次纸笔类型检查。假设应显示第一份文件的所有者，先从分页对象取出条目，再取第一项、所有者和姓名。空列表是一种合法结果，这时第一项并不存在。即便类型工具没有警告，也应在页面先处理空列表，或者在读取第一项时主动检查它是否存在。

> 自测：把接口返回值声明为 Profile，服务端漏发 menus 时，浏览器会自动填入空数组吗？

> 答案：不会。类型声明不会修改响应。当前 loadAccess 在发现必要数组缺失时抛出版本不一致的错误，避免把接口异常表现为账号没有菜单。
