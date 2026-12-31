"""从 evaluate.py 的纯计数结果生成可打印的离线报告，不嵌入原件、样本编号或外部资源。"""
import argparse
from html import escape
import json
import math
import os

from dataset import private_root
from prompt import unique

METHODS = {"A": "号码规则", "B": "字符 TF-IDF 最近邻", "C": "TF-IDF 逻辑回归",
           "D": "千问基座", "E": "千问微调", "AB": "现有组合",
           "AB+D": "现有组合与基座", "AB+E": "现有组合与微调"}
LABELS = ("公开", "内部", "机密", "高度机密", "需人工确认")
STYLE = """
body{font:15px/1.6 system-ui,sans-serif;color:#183543;background:#f4f7f8;margin:0}
main{margin:auto;padding:4vw;max-width:1050px;background:white}
header{color:#056656;letter-spacing:.06em;border-bottom:2px solid;padding-bottom:12px}
h1{line-height:1.2;font-size:clamp(24px,4vw,36px);margin:32px 0 14px}
h2{font-size:20px;margin-top:38px}p{color:#425962;max-width:52em}
div{overflow:auto}table{width:100%;border-collapse:collapse;font-variant-numeric:tabular-nums}
th,td{text-align:right;white-space:nowrap;border-bottom:1px solid #dce6e8;padding:9px}
th:first-child{text-align:left}thead{background:#edf4f5}
.bar{display:flex;background:#e6ebed;height:10px;width:100%;min-width:120px}
i{display:inline-block;width:10px;height:10px}i:not(.bar i){margin:0 4px 0 12px}
.c0{background:#008575}.c1{background:#4271aa}.c2{background:#d78525}
.c3{background:#a53d58}.c4{background:#a9bac1}
svg{display:block;width:100%;min-width:540px;max-width:900px;font-size:13px}
svg text{fill:#425962}
@media print{body{background:white;font-size:10pt}main{padding:0}
*{print-color-adjust:exact}section,tr{break-inside:avoid}h2,h3{break-after:avoid}th,td{padding:5px}}
"""


def fmt(value, pattern=".1%"):
    return "—" if value is None else format(value, pattern)


def table(headings, rows):
    head = "".join(f"<th>{title}</th>" for title in headings)
    body = "".join(f"<tr><th>{first}</th>" + "".join(f"<td>{v}</td>" for v in values) + "</tr>"
                   for first, *values in rows)
    return f"<div><table><thead><tr>{head}</tr></thead><tbody>{body}</tbody></table></div>"


def loss_chart(record):
    """损失横轴为已更新的步数。训练和验证的采样间隔可以不同，禁止臆补缺失的验证点。"""
    steps = int(record["steps"])
    curves = {}
    for key, loss, color in (("train", "train_loss", "#008575"), ("validation", "val_loss", "#a53d58")):
        points = [(int(r["iteration"]), float(r[loss])) for r in record[key]]
        if not points or steps <= 0 or not all(0 <= i <= steps and math.isfinite(y) and y >= 0
                                               for i, y in points):
            raise ValueError("损失数据缺失或超出范围")
        curves[color] = points
    ceiling = max(.01, max(value for points in curves.values() for _, value in points))
    svg = ['<svg viewBox="0 0 790 230" role="img" aria-label="训练与验证损失随更新步数的变化">']
    for i in range(5):
        y = 190 - i * 42
        svg.append(f'<path d="M60 {y}H760" stroke="#dae6e8"/>'
                   f'<text x="48" y="{y + 4}" text-anchor="end">{ceiling * i / 4:.3f}</text>')
    for step in sorted({round(steps * i / 5) for i in range(6)}):
        svg.append(f'<text x="{60 + step * 700 / steps}" y="215" text-anchor="middle">{step}</text>')
    for color, points in curves.items():
        xy = [(60 + step * 700 / steps, 190 - 168 * loss / ceiling) for step, loss in points]
        coords = " ".join(f"{x:.2f},{y:.2f}" for x, y in xy)
        svg.append(f'<polyline fill="none" stroke="{color}" stroke-width="2.6" points="{coords}"/>')
        if len(xy) < 60:
            for x, y in xy:
                svg.append(f'<circle cx="{x:.2f}" cy="{y:.2f}" r="3.8" fill="{color}"/>')
    first, last = curves["#a53d58"][0], curves["#a53d58"][-1]
    note = ("单档公告只用于检验训练与适配器重载，未将试跑权重用于上面的评测。"
            if record["mode"] == "pilot" else "适配器依验证集选取，留出测试集不参与选取。")
    return f"""<section><h2>训练与验证损失</h2><p>{note}</p>
<p>训练 {int(record['train_count'])} 份，验证 {int(record['valid_count'])} 份，更新 {steps} 步。
耗时 {float(record['train_seconds']):.1f} 秒，MLX 峰值 {float(record['peak_gb']):.2f} GB。</p>
<p><i class="c0"></i>训练损失<i class="c3"></i>验证损失　·　横轴为更新步数</p>
<div>{''.join(svg)}</svg></div>
<p>验证损失从第 {first[0]} 步的 {first[1]:.4f} 变为第 {last[0]} 步的 {last[1]:.4f}。
保存第 {int(record['selected_step'])} 步的权重。损失反映目标序列的拟合程度，无法代替业务评测。</p></section>"""


def render(data, training=None):
    pilot = data["pilot"]
    title = "公开公告候选的建议分布" if pilot else "四档文件密级留出评测"
    note = ("公开渠道的短公告尚未人工核标。颜色代表各方法给出的建议，无法据此判断对错或推断敏感文件检出能力。"
            "清洗阶段已排除联系方式等风险项并掩码数字，因此号码规则的结果只适用于处理后的文本。"
            if pilot else "每份文档只计一次。未给出建议计入该档漏识别，敏感低判与人工复核分别统计。")
    methods = [(f"{key} · {name}", data["methods"][key])
               for key, name in METHODS.items() if key in data["methods"]]
    distribution, latency, metrics, details = [], [], [], []
    for name, r in methods:
        counts = [int(r["counts"][level]) for level in data["columns"]]
        bar = "".join(f'<i class="c{i}" style="width:{n / r["n"]:.5%}"></i>' for i, n in enumerate(counts))
        distribution.append([name, *counts, fmt(r["coverage"]), f'<span class="bar">{bar}</span>'])
        t = r.get("timing")
        if t:
            latency.append([name, *[fmt(t.get(k), ".3f") for k in
                                    ("loadMs", "firstMs", "medianMs", "warmMedianMs", "p95Ms", "totalMs")],
                            fmt(r.get("mlxPeakMiB"), ".1f")])
        if not pilot:
            metrics.append([name, fmt(r["accuracy"]), fmt(r["answeredAccuracy"]), fmt(r["macroF1"], ".3f"),
                            fmt(r["publicHigherRate"]), f'{r["sensitiveLower"]:d}/{r["sensitive"]:d}',
                            fmt(r["sensitiveLowerRate"]), int(r["sensitiveReview"]), int(r["restrictedToConfidential"])])
            matrix_rows = []
            for i, (level, row) in enumerate(zip(data["rows"], r["matrix"], strict=True)):
                scores = r["perLevel"][level]
                matrix_rows.append([LABELS[i], *map(int, row), int(scores["n"]), fmt(scores["precision"]),
                                    fmt(scores["recall"]), fmt(scores["f1"], ".3f")])
            details.append(f"<section><h3>{name}</h3>" +
                           table(["真实 ↓ 建议 →", *LABELS, "样本", "精确率", "召回率", "F1"], matrix_rows) +
                           "</section>")
    legend = "".join(f'<i class="c{i}"></i>{label}' for i, label in enumerate(LABELS))
    html = f"""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>密屿 · {title}</title><style>{STYLE}</style><main>
<header>密屿　/　文件分级实验　 ·　 {escape(data['startedUtc'][:10])} UTC</header>
<h1>{title}</h1><p>{note}</p>
<p>共 {data['documents']:d} 份文档，分为 {data['groups']:d} 组。正文中位长度 {data['medianChars']:g} 字符，最长 {data['maxChars']:d} 字符。</p>
<h2>建议分布与覆盖率</h2><p>{legend}</p>
{table(['方法', *LABELS, '覆盖率', '占比'], distribution)}
<p>覆盖率为给出有效建议的份数占全部文档的比例。AB 调用现有 Java 组合逻辑。</p>"""
    if "D" in data["methods"]:
        html += ("<p>千问从六种等级与依据组合、空对象中选择，空对象计入需人工确认。"
                 "加入千问的组合仅离线模拟同一份文件取较严建议，未计网络和服务超时。</p>")
    if not pilot:
        html += "<h2>同一测试集上的分类表现</h2>" + table(
            ["方法", "整体准确率", "已答准确率", "宏 F1", "公开高判率", "敏感低判", "低判率", "敏感复核", "高度机密判机密"], metrics)
        html += ("<p>敏感低判的分母为所有机密和高度机密文件，分子为其中判为公开或内部的文件。"
                 "公开高判指把公开文件判为任一更严等级。</p><h2>混淆矩阵</h2>" + "".join(details))
    return html + f"""<h2>单文档处理耗时（毫秒）</h2>
{table(['方法', '加载', '首份', '中位数', '后续中位数', 'P95', '累计推理', 'MLX 峰值 MiB'], latency)}
<p>各组串行测量。P95 至少需要 20 份样本。横线表示无数据或不适用。耗时不含训练、模型加载、进程启动和服务调用。
JSONL 读取与解析 {data['parseMs']:.2f} 毫秒。Python 主进程峰值常驻内存 {data['pythonPeakRssMiB']:.1f} MiB。MLX 峰值单独统计各模型的活跃分配，不能与主进程内存相加。</p>
{loss_chart(training) if training else ''}</main></html>"""


def origins(source, trace, data):
    """原始来源信息限于预先登记的集合与汇总数量，避免把本机文件路径、摘要或正文嵌入页面。"""
    chosen = source["selected"]
    scanned = source["scanned"]
    if (source["sha256"] != trace["data"] or source["groups"] != data["groups"]
            or chosen["bid"] + chosen["docfee"] != data["documents"]):
        raise ValueError("采集与评测版本不一致")
    return f"""<p>来源为 Bid Announcement 和 DocFEE v3。从 {scanned['bid']:,d} 条招投标资料中选出 {chosen['bid']:d} 份，
从 {scanned['docfee']:,d} 条金融公告中选出 {chosen['docfee']:d} 份。原任务的抽取回答和事件标签已剔除。</p>
<p>基座为 Qwen3.5-2B 4bit。请先看下方训练前后的分布和合成样例的低判数，再解读损失曲线。</p>"""


def pilot_checks(trace, contrast, regression):
    """同一适配器分别观察公开文档的输出漂移、项目合成回归的低判。两类数字绝不相加。"""
    if (contrast.get("pilot") is not True or regression.get("syntheticOnly") is not True
            or contrast["data"] != trace["data"] or contrast["split"] != trace["split"]
            or any(result[key] != trace[key] for result in (contrast, regression) for key in ("model", "adapter"))):
        raise ValueError("附加对照的语料或权重不一致")
    counts = []
    for name, tag in (("基座", "before"), ("十步试跑", "after")):
        group = contrast[tag]
        line = [int(group["counts"][level]) for level in contrast["labels"]]
        if sum(line) != contrast["documents"]:
            raise ValueError("补充对照样本量不一致")
        counts.append([name, *line, fmt(group["timing"]["medianMs"], ".1f")])
    cases = []
    for tag, name in (("AB", "现有规则与近邻"), ("base", "千问基座"), ("pilot", "十步试跑"),
                      ("AB+base", "现有组合与基座"), ("AB+pilot", "现有组合与试跑")):
        r = regression["methods"][tag]
        cases.append([name, f'{r["correct"]:d}/{r["n"]:d}', f'{r["sensitiveLower"]:d}/{r["sensitive"]:d}',
                      int(r["sensitiveReview"]), fmt(r["macroF1"], ".3f")])
    return f"""<section><h2>同一批公告在训练前后得到什么建议？</h2>
<p>排除用于试跑和验证的文档家族，另取 {contrast['documents']:d} 份。这里只能观察建议是否偏向单一档位。</p>
{table(['版本', *LABELS, '中位毫秒'], counts)}</section>
<section><h2>用已有合成样例检查低判风险</h2>
<p>另取项目已有的 {regression['documents']:d} 份合成留出样例，只做推理。敏感低判指机密或高度机密被判为公开、内部。
组合取较严等级。下表只能说明这些合成用例的表现，不代表真实企业文件的识别能力。</p>
{table(['方法', '判对份数', '敏感低判', '敏感转人工', '宏 F1'], cases)}
<p><strong>单档试跑适配器仅供离线实验，业务服务拒绝加载。</strong></p></section>"""


def combine(data, trace, mode):
    """只合并同一批数据和权重的结果。私有摘要只作校验，不导出为展示字段。"""
    fields = ("data", "model") if mode == "pilot" else ("data", "model", "adapter")
    if (trace.get("mode") != mode or trace.get("reload") is not True or data["pilot"] != (mode == "pilot")
            or any(not trace.get(k) or data.get(k) != trace[k] for k in fields)):
        raise ValueError("训练与评测的版本不一致")
    return render(data, trace)


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=private_root, required=True)
    parser.add_argument("--mode", choices=("pilot", "formal"), required=True)
    parser.add_argument("--include-checks", action="store_true", help="仅试跑报告附加公告前后对照与合成回归")
    args = parser.parse_args()
    directory = args.root / "reports"
    prefix = "pilot-" if args.mode == "pilot" else ""
    try:
        def load(filename):
            return json.loads((directory / filename).read_text(encoding="utf-8"), object_pairs_hook=unique)

        output = directory / (prefix + "report.html")
        trace = load(args.mode + "-training.json")
        data = load(prefix + "evaluation.json")
        html = combine(data, trace, args.mode)
        if args.include_checks:
            if args.mode != "pilot":
                raise ValueError
            details = origins(load("prepare.json"), trace, data)
            html = html.replace("<h2>建议分布", details + "<h2>建议分布")
            checks = pilot_checks(trace, load("pilot-contrast.json"), load("synthetic-regression.json"))
            html = html.replace("</main>", checks + "</main>")
        if output.is_symlink():
            raise ValueError
        output.write_text(html, encoding="utf-8")
        print(output.name)
    except (ValueError, KeyError, TypeError, OSError, IndexError, ZeroDivisionError):
        parser.error("请核对同批评测、训练及适配器重载记录")
