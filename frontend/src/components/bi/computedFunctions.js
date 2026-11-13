/**
 * 计算字段编辑器里的函数目录。
 *
 * <p>卡片编辑器全量展示；数据流算子只展示执行引擎真正支持的那部分（见
 * {@code DevExpressionValidator.FUNCTIONS}）——两边共用同一份目录，避免函数名漂移。
 */
export const COMPUTED_FUNCTIONS = [
  { name: 'SUM', group: '聚合', signature: 'SUM(数值)', hint: '求和' },
  { name: 'AVG', group: '聚合', signature: 'AVG(数值)', hint: '平均值' },
  { name: 'COUNT', group: '聚合', signature: 'COUNT(字段)', hint: '计数' },
  { name: 'COUNT_DISTINCT', group: '聚合', signature: 'COUNT(DISTINCT 字段)', hint: '去重计数' },
  { name: 'MIN', group: '聚合', signature: 'MIN(字段)', hint: '最小值' },
  { name: 'MAX', group: '聚合', signature: 'MAX(字段)', hint: '最大值' },
  { name: 'ABS', group: '数学', signature: 'ABS(数值)', hint: '绝对值' },
  { name: 'CEIL', group: '数学', signature: 'CEIL(数值)', hint: '向上取整' },
  { name: 'FLOOR', group: '数学', signature: 'FLOOR(数值)', hint: '向下取整' },
  { name: 'ROUND', group: '数学', signature: 'ROUND(数值, 小数位)', hint: '四舍五入' },
  { name: 'MOD', group: '数学', signature: 'MOD(数值, 除数)', hint: '取余' },
  { name: 'CONCAT', group: '文本', signature: 'CONCAT(字段, 字段)', hint: '拼接文本' },
  { name: 'LENGTH', group: '文本', signature: 'LENGTH(字段)', hint: '字符长度' },
  { name: 'LOWER', group: '文本', signature: 'LOWER(字段)', hint: '转小写' },
  { name: 'UPPER', group: '文本', signature: 'UPPER(字段)', hint: '转大写' },
  { name: 'SUBSTR', group: '文本', signature: 'SUBSTR(字段, 起点, 长度)', hint: '截取文本' },
  { name: 'TRIM', group: '文本', signature: 'TRIM(字段)', hint: '去掉首尾空格' },
  { name: 'REPLACE', group: '文本', signature: 'REPLACE(字段, 原值, 新值)', hint: '替换文本' },
  { name: 'COALESCE', group: '文本', signature: 'COALESCE(字段, 默认值)', hint: '空值取默认' },
  { name: 'IFNULL', group: '文本', signature: 'IFNULL(字段, 默认值)', hint: '空值取默认（MySQL）' },
  { name: 'NULLIF', group: '文本', signature: 'NULLIF(表达式, 值)', hint: '相等时返回空' },
  { name: 'DATE', group: '日期', signature: 'DATE(字段)', hint: '截取日期' },
  { name: 'YEAR', group: '日期', signature: 'YEAR(字段)', hint: '取年份' },
  { name: 'MONTH', group: '日期', signature: 'MONTH(字段)', hint: '取月份' },
  { name: 'DAY', group: '日期', signature: 'DAY(字段)', hint: '取日' },
  { name: 'DATE_FORMAT', group: '日期', signature: 'DATE_FORMAT(字段, 格式)', hint: '格式化日期' },
  { name: 'DATEDIFF', group: '日期', signature: 'DATEDIFF(结束, 开始)', hint: '相差天数' },
  { name: 'CASE', group: '逻辑', signature: 'CASE WHEN 条件 THEN 值 ELSE 值 END', hint: '条件取值' },
  { name: 'CASE_WHEN', group: '逻辑', signature: 'CASE 字段 WHEN 值 THEN 值 ELSE 值 END', hint: '按值分支' }
]

export const COMPUTED_FUNCTION_GROUPS = ['全部', '聚合', '数学', '文本', '日期', '逻辑']

/** 卡片编辑器的字段类型下拉；数据流算子会换成 CAST 类型。 */
export const COMPUTED_FIELD_TYPES = [
  { value: 'NUMBER', label: '数值' },
  { value: 'TEXT', label: '文本' },
  { value: 'DATE', label: '日期' }
]
