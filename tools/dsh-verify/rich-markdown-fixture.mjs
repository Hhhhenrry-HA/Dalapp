// Static mock data; no network or model is needed to produce the Markdown.
export const richPrompt = 'RICH_MARKDOWN_FIXTURE'
export const richTitle = 'MobileRichFixture'
export const richChinese = '中文段落：浣熊沿着白堤散步，在湖边看到了晚霞。'
export const richReply = [
  richChinese.repeat(6),
  '',
  '| 城市 | 地点 | 活动 | 时间 | 交通 | 备注 |',
  '| --- | --- | --- | --- | --- | --- |',
  '| 浙江杭州 | 西湖北山街 | 沿湖步行并拍摄西湖远景 | 星期六下午四点半 | 乘坐地铁换乘公交 | 观察夕阳与湖面的颜色变化 |',
  '| 浙江杭州 | 孤山西泠桥 | 看湖面晚霞与远处的山 | 星期六下午六点半 | 沿白堤向西步行 | 返回途中注意路面湿滑 |',
  '',
  '```text',
  `single_unwrapped_code_line_${'0123456789abcdef'.repeat(14)}_end`,
  '```',
  '',
  '正文应随视口宽度换行，表格和代码分别在自己的区域内滑动。',
].join('\n')
