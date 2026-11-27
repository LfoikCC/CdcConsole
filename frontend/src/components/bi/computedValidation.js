/**
 * 计算字段表达式的静态校验。
 *
 * <p>公式会原样拼进 SQL，语法错误过去要等字段拖进卡片、预览取数时才报出来。
 * 这里在弹窗点「确定」时先拦一遍最常见的语法问题，错误留在弹窗里改。
 *
 * <p>只查语法结构，不做完整 SQL 语义校验：类型是否匹配、方言差异仍以执行引擎为准。
 * 同一个弹窗也被数据流的「添加计算列」复用，函数目录由调用方传入。
 */

/** 后面带括号但不是函数调用的关键字，不能按「未知函数」报错。 */
const SQL_KEYWORDS = new Set([
  'CASE', 'WHEN', 'THEN', 'ELSE', 'END', 'AND', 'OR', 'NOT', 'IN', 'IS', 'LIKE',
  'BETWEEN', 'EXISTS', 'DISTINCT', 'AS', 'CAST', 'CONVERT', 'NULL', 'TRUE', 'FALSE',
  'SELECT', 'FROM', 'WHERE', 'GROUP', 'ORDER', 'BY', 'HAVING', 'ON', 'IF'
])

/** 目录里没列、但方言里常见且无害的函数。 */
const EXTRA_FUNCTIONS = new Set([
  'NOW', 'CURRENT_DATE', 'CURRENT_TIMESTAMP', 'STR_TO_DATE', 'DATE_FORMAT',
  'CONCAT_WS', 'ABS', 'ROUND', 'COALESCE'
])

/**
 * 校验表达式，返回错误文案；合法时返回 null。
 *
 * @param {string} expr 用户写的表达式
 * @param {Array<{name:string}>} functions 允许的函数目录
 */
export function validateComputedExpression(expr, functions = []) {
  const text = String(expr || '').trim()
  if (!text) return '请填写计算表达式'

  // 1. 字符串与注释：先逐字符走一遍，字符串里的括号 / 关键字都不参与结构判断
  let quote = null
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i]
    if (quote) {
      if (ch === quote) {
        if (text[i + 1] === quote) { i += 1; continue } // SQL 里用 '' 转义单引号
        quote = null
      }
      continue
    }
    if (ch === "'" || ch === '"' || ch === '`') { quote = ch; continue }
    if (ch === ';' || (ch === '-' && text[i + 1] === '-') || (ch === '/' && text[i + 1] === '*')) {
      return '表达式里不允许分号或 SQL 注释'
    }
  }
  if (quote) return '字符串引号没有闭合'

  // 把字符串整体替换掉，后面只扫结构字符
  const code = text.replace(/'(?:''|[^'])*'/g, "''")

  // 2. 括号：函数少一个右括号是这类错误里最常见的
  let depth = 0
  for (const ch of code) {
    if (ch === '(') depth += 1
    else if (ch === ')') {
      depth -= 1
      if (depth < 0) return '括号不匹配：多了一个右括号'
    }
  }
  if (depth > 0) return '括号不匹配：少了一个右括号'

  // 3. 字段占位符：{字段名} 要成对、不能为空
  const opens = (code.match(/\{/g) || []).length
  const closes = (code.match(/\}/g) || []).length
  if (opens !== closes) return '字段占位符不匹配：{字段名} 没有写完整'
  if (/\{\s*\}/.test(code)) return '存在空的字段占位符'

  // 4. CASE / WHEN / THEN / ELSE / END 必须成对且顺序正确
  const stack = []
  const tokens = [...code.matchAll(/\{[^}]*\}|[A-Za-z_][A-Za-z0-9_]*/g)].map(match => match[0].toUpperCase())
  for (const token of tokens) {
    if (token === 'CASE') {
      stack.push({ when: false, then: false })
      continue
    }
    if (token === 'WHEN') {
      if (!stack.length) return 'WHEN 必须写在 CASE 表达式里'
      stack[stack.length - 1].when = true
      continue
    }
    if (token === 'THEN') {
      if (!stack.length || !stack[stack.length - 1].when) return 'THEN 前面缺少 WHEN'
      stack[stack.length - 1].then = true
      continue
    }
    if (token === 'ELSE') {
      if (!stack.length || !stack[stack.length - 1].then) return 'ELSE 前面缺少 THEN'
      continue
    }
    if (token === 'END') {
      if (!stack.pop()) return 'END 没有对应的 CASE'
    }
  }
  if (stack.length) return 'CASE 表达式缺少 END'

  // 5. 函数名：目录之外的函数拼到 SQL 里大概率是运行时才知道的错，这里先拦
  const allowed = new Set(functions.map(item => String(item?.name || '').toUpperCase()))
  for (const match of code.matchAll(/([A-Za-z_][A-Za-z0-9_]*)\s*\(/g)) {
    const fn = match[1].toUpperCase()
    if (SQL_KEYWORDS.has(fn) || EXTRA_FUNCTIONS.has(fn) || allowed.has(fn)) continue
    return `未知函数：${match[1]}`
  }

  // 6. 明显没写完的表达式
  if (/[+\-*/,]\s*$/.test(text)) return '表达式末尾缺少内容'

  return null
}
