/** 受控接口与真实工作台共用的合成对账单。仅在测试进程内生成，不读取用户文件。 */
import { ZipWriter, Uint8ArrayWriter, TextReader } from '@zip.js/zip.js/lib/zip-core-native.js'

const main = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main'
const rel = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const pkg = 'http://schemas.openxmlformats.org/package/2006/relationships'
export const kind = 'application/vnd.openxmlformats-officedocument.spreadsheetml'
export const headers = ['业务编号', '数量', '备注']
export const baseline = [headers, ['001', 10, '不变'], ['003', 20, null], ['002', 30, '待核对']]
export const revision = [['备注', '业务编号', '数量'], ['已核对', '002', 29], ['不变', '001', 10], [null, '004', 9]]

/** 生成受控工作表，覆盖共享字符串和内联字符串、空位、数字、错列及表头异常。 */
export async function workbook(rows, shared = false) {
  const writer = new ZipWriter(new Uint8ArrayWriter(), { useWebWorkers: false })
  const add = (name, text) => writer.add(name, new TextReader(text))
  const strings = []
  const body = rows.map((values, i) => {
    const cells = values.map((value, j) => {
      const prefix = j < 26 ? '' : String.fromCharCode(64 + Math.floor(j / 26))
      const ref = prefix + String.fromCharCode(65 + j % 26) + (i + 1)
      if (value === null) return ''
      if (typeof value === 'number') return `<c r="${ref}"><v>${value}</v></c>`
      if (value === '=1') return `<c r="${ref}"><f>1</f><v>1</v></c>`
      if (shared) return `<c r="${ref}" t="s"><v>${strings.push(value) - 1}</v></c>`
      return `<c r="${ref}" t="inlineStr"><is><t>${value}</t></is></c>`
    }).join('')
    return `<row r="${i + 1}">${cells}</row>`
  }).join('')
  await add('[Content_Types].xml', `<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
    <Override PartName="/xl/workbook.xml" ContentType="${kind}.sheet.main+xml"/>
    <Override PartName="/xl/worksheets/sheet1.xml" ContentType="${kind}.worksheet+xml"/>
    ${shared ? `<Override PartName="/xl/sharedStrings.xml" ContentType="${kind}.sharedStrings+xml"/>` : ''}</Types>`)
  await add('_rels/.rels', `<Relationships xmlns="${pkg}"><Relationship Id="rId1" Type="${rel}/officeDocument" Target="xl/workbook.xml"/></Relationships>`)
  await add('xl/workbook.xml', `<workbook xmlns="${main}" xmlns:r="${rel}"><sheets><sheet name="明细" sheetId="1" r:id="rId1"/></sheets></workbook>`)
  await add('xl/_rels/workbook.xml.rels', `<Relationships xmlns="${pkg}"><Relationship Id="rId1" Type="${rel}/worksheet"
    Target="${shared ? '/xl/' : ''}worksheets/sheet1.xml"/>${shared ? `<Relationship Id="rId2" Type="${rel}/sharedStrings" Target="sharedStrings.xml"/>` : ''}</Relationships>`)
  await add('xl/worksheets/sheet1.xml', `<worksheet xmlns="${main}"><sheetData>${body}</sheetData></worksheet>`)
  if (shared) await add('xl/sharedStrings.xml', `<sst xmlns="${main}">${strings.map(s => `<si><t>${s}</t></si>`).join('')}</sst>`)
  return Buffer.from(await writer.close())
}
