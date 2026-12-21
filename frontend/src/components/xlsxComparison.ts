/**
 * 只处理两次下载均已获准的原件。只在当前页面读取表头、业务编号和单元格原值，
 * 不执行公式、不访问工作簿中的外部链接。任一版不能完整核对时不返回部分结果。
 */
import { BlobReader, ZipReader, type FileEntry } from '@zip.js/zip.js/lib/zip-core-native.js'

const main = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main'
const relations = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const keyName = '业务编号'
const unsupported = '请使用首行为列名、只含一张普通工作表的 XLSX 文件。'
const tooLarge = '单版文件限 2 MiB，最多 2,000 行数据、64 列，单个 XML 部件限 4 MiB。'
const maxPartBytes = 4 * 1024 * 1024
export const maxWorkbookBytes = 2 * 1024 * 1024

interface Sheet { columns: string[]; rows: Map<string, string[]> }
interface Change { column: string; before: string; after: string }
interface Difference { id: string; kind: '新增' | '删除' | '改动'; changes: Change[] }
export interface Comparison { differences: Difference[]; added: number; removed: number; modified: number; same: number }

class SheetError extends Error {}

/** 先限制目录标称大小，再按实际解压字节计数并核对校验和。只读取指定部件，拒绝外部实体。 */
async function xml(entry: FileEntry | undefined, signal: AbortSignal): Promise<Element> {
  if (!entry || entry.encrypted) throw new SheetError(unsupported)
  if (entry.uncompressedSize > maxPartBytes) throw new SheetError(tooLarge)
  const utf8 = new TextDecoder('utf-8', { fatal: true })
  let size = 0, source = ''
  const sink = new WritableStream<Uint8Array>({
    write(bytes) {
      size += bytes.byteLength
      if (size > maxPartBytes) throw new SheetError(tooLarge)
      source += utf8.decode(bytes, { stream: true })
    },
  })
  await entry.getData(sink, { signal, useWebWorkers: false, checkCrc32: true })
  source += utf8.decode()
  if (size !== entry.uncompressedSize || /<!DOCTYPE|<!ENTITY/i.test(source)) throw new SheetError(unsupported)
  const root = new DOMParser().parseFromString(source, 'application/xml').documentElement
  if (root.localName === 'parsererror') throw new SheetError(unsupported)
  return root
}

/** 从工作簿关系解析工作表路径，只接受包内的常规工作表。绝不将关系目标交给网络请求。 */
async function readSheet(blob: Blob, signal: AbortSignal): Promise<Sheet> {
  if (blob.size > maxWorkbookBytes) throw new SheetError(tooLarge)
  const archive = new ZipReader(new BlobReader(blob))
  const entries = new Map<string, FileEntry>()
  try {
    for await (const entry of archive.getEntriesGenerator({ signal })) {
      if (entry.directory) continue
      if (entries.size >= 128 || entries.has(entry.filename)) throw new SheetError(unsupported)
      entries.set(entry.filename, entry)
    }
    const book = await xml(entries.get('xl/workbook.xml'), signal)
    const sheets = book.getElementsByTagNameNS(main, 'sheet')
    if (book.localName !== 'workbook' || sheets.length !== 1) throw new SheetError(unsupported)
    const id = sheets[0].getAttributeNS(relations, 'id')
    const links = await xml(entries.get('xl/_rels/workbook.xml.rels'), signal)
    const match = Array.from(links.children).filter(link => id && link.getAttribute('Id') === id)
    const target = match[0]?.getAttribute('Target')?.replace(/^\/xl\//, '')
    if (match.length !== 1 || match[0].getAttribute('Type') !== relations + '/worksheet'
      || match[0].getAttribute('TargetMode') === 'External' || !target || !/^worksheets\/[^/\\]+\.xml$/.test(target)) {
      throw new SheetError(unsupported)
    }
    const shared: string[] = []
    if (entries.has('xl/sharedStrings.xml')) {
      const strings = await xml(entries.get('xl/sharedStrings.xml'), signal)
      if (strings.localName !== 'sst') throw new SheetError(unsupported)
      for (const item of strings.getElementsByTagNameNS(main, 'si')) shared.push(textValue(item))
    }
    return readRows(await xml(entries.get('xl/' + target), signal), shared)
  } finally {
    await archive.close()
  }
}

/** 共享文本和内联文本均可包含多个富文本片段，忽略字体、颜色和拼音标注。 */
function textValue(item: Element): string {
  return Array.from(item.getElementsByTagNameNS(main, 't'))
    .filter(t => t.parentElement?.localName !== 'rPh').map(t => t.textContent).join('')
}

/** 保留文本前导零。数字使用存储原值，日期不按显示格式换算。拒绝未知类型和失效的文本索引。 */
function valueOf(cell: Element, shared: string[]): string {
  const raw = cell.getElementsByTagNameNS(main, 'v')[0]?.textContent ?? ''
  switch (cell.getAttribute('t')) {
    case 'inlineStr': return textValue(cell)
    case 's':
      if (!/^\d+$/.test(raw) || shared[Number(raw)] === undefined) throw new SheetError(unsupported)
      return shared[Number(raw)]
    case 'b':
      if (raw !== '0' && raw !== '1') throw new SheetError(unsupported)
      return raw === '1' ? 'TRUE' : 'FALSE'
    case null: case 'n': case 'd': case 'str': return raw
    default: throw new SheetError('表格包含错误值或不支持的单元格类型，请先核对原件。')
  }
}

/** 空白单元格可以在文件中省略，按坐标还原列号，避免右侧数据被误填入左侧空列。 */
function readRows(sheet: Element, shared: string[]): Sheet {
  const data = sheet.getElementsByTagNameNS(main, 'sheetData')
  if (sheet.localName !== 'worksheet' || data.length !== 1) throw new SheetError(unsupported)
  if (sheet.getElementsByTagNameNS(main, 'f').length || sheet.getElementsByTagNameNS(main, 'mergeCells').length) {
    throw new SheetError('暂不支持公式或合并单元格，请使用普通明细表。')
  }
  let columns: string[] = [], key = -1, last = 0
  const rows = new Map<string, string[]>()
  for (const row of data[0].children) {
    const index = Number(row.getAttribute('r'))
    if (row.localName !== 'row' || !Number.isInteger(index) || index <= last) throw new SheetError(unsupported)
    if (index > 2001) throw new SheetError(tooLarge)
    last = index
    const values: string[] = []
    for (const cell of row.children) {
      const ref = /^([A-Z]+)(\d+)$/.exec(cell.getAttribute('r') ?? '')
      if (cell.localName !== 'c' || !ref || Number(ref[2]) !== index) throw new SheetError(unsupported)
      let column = 0
      for (const c of ref[1]) column = column * 26 + c.charCodeAt(0) - 64
      if (column > 64) throw new SheetError(tooLarge)
      if (values[column - 1] !== undefined) throw new SheetError(unsupported)
      const value = valueOf(cell, shared)
      // 同一串共享文本可能在许多行中反复出现，单元格也需限长，防止明细视图反复渲染大段文本。
      if (value.length > 4096) throw new SheetError('单元格内容过长，每格最多支持 4,096 个字符。')
      values[column - 1] = value
    }
    if (index === 1) {
      columns = Array.from(values, value => value?.trim() ?? '')
      if (columns.includes('') || new Set(columns).size !== columns.length) throw new SheetError('首行列名不能留空或重复。')
      key = columns.indexOf(keyName)
      if (key < 0) throw new SheetError('首行缺少“业务编号”列。')
      continue
    }
    if (!values.some(value => value !== '')) continue
    if (values.length > columns.length) throw new SheetError('数据超出了首行列名范围。')
    const id = values[key]?.trim()
    if (!id || rows.has(id)) throw new SheetError(`第 ${index} 行的业务编号${id ? '重复' : '为空'}，请核对原件。`)
    rows.set(id, values)
  }
  if (key < 0) throw new SheetError('首行缺少“业务编号”列。')
  return { columns, rows }
}

/** 按列名定位同一字段，不比较行号与列序。只交给视图业务编号及有变化的字段。 */
export async function compareWorkbooks(before: Blob, after: Blob, signal: AbortSignal): Promise<Comparison> {
  try {
    const left = await readSheet(before, signal)
    const right = await readSheet(after, signal)
    const mapping = left.columns.map(column => right.columns.indexOf(column))
    if (left.columns.length !== right.columns.length || mapping.includes(-1)) {
      throw new SheetError('两版列名不一致，请选择列名相同的版本。')
    }
    const result: Comparison = { differences: [], added: 0, removed: 0, modified: 0, same: 0 }
    for (const [id, row] of left.rows) {
      const other = right.rows.get(id)
      if (!other) {
        result.removed++
        result.differences.push({ id, kind: '删除', changes: [] })
        continue
      }
      const changes: Change[] = []
      left.columns.forEach((column, i) => {
        const before = row[i] ?? '', after = other[mapping[i]] ?? ''
        if (column !== keyName && before !== after) changes.push({ column, before, after })
      })
      if (changes.length) {
        result.modified++
        result.differences.push({ id, kind: '改动', changes })
      } else result.same++
    }
    for (const id of right.rows.keys()) {
      if (left.rows.has(id)) continue
      result.added++
      result.differences.push({ id, kind: '新增', changes: [] })
    }
    return result
  } catch (error) {
    // 解压器和 XML 解析器的底层错误可能含原始内容，界面只显示可操作的格式提示。
    if (signal.aborted || error instanceof SheetError) throw error
    throw new SheetError('无法读取工作簿，请核对文件格式并使用支持原生解压的新版浏览器。')
  }
}
