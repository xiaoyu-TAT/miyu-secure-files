"""密屿隔离运营演练。与 test_operations.py 同用，不能连接业务服务。

先看 workspace 如何创建一次性目录，再看 handle 与 restore，最后看日档和缺档应急。
个人信息、核验、审批结果和时钟均为合成输入。运行入口只在测试模块，拒绝外部参数。
SQLite 模型仅投影少量业务字段，不持有口令、不导出正文，不定义正式数据库迁移。
"""

import hashlib
import json
import sqlite3
from contextlib import closing, contextmanager
from datetime import UTC, date, datetime, timedelta
from pathlib import Path
from stat import S_IMODE
from tempfile import TemporaryDirectory
from uuid import UUID

from drill import Entry, request, review


@contextmanager
def workspace():
    """每个场景隔离主数据、外部决定台账和故障副本。测试结束后再核对根目录消失。"""
    with TemporaryDirectory(prefix="miyu-privacy-") as tmp:
        root = Path(tmp)
        with closing(sqlite3.connect(root / "records.db")) as db:
            # 仅保留账号标识和展示名。索引与缓存使用单独数据行，以便直接核实联动处置。
            # 附加库放在同一临时卷中，主库快照不携带工单和后续决定。
            db.execute("ATTACH DATABASE ? AS ops", (str(root / "operations.db"),))
            db.executescript("""
                CREATE TABLE accounts(id INTEGER PRIMARY KEY, display_name TEXT, restricted INTEGER);
                CREATE TABLE copies(id INTEGER, kind TEXT, display_name TEXT, PRIMARY KEY(id,kind));
                CREATE TABLE ops.tickets(id INTEGER PRIMARY KEY, subject INTEGER, action TEXT,
                    status TEXT, received TEXT DEFAULT CURRENT_TIMESTAMP, resolved TEXT);
                CREATE TABLE ops.decisions(seq INTEGER PRIMARY KEY, subject INTEGER, outcome TEXT);
                CREATE TABLE ops.changes(subject INTEGER PRIMARY KEY, approved_name TEXT);
                CREATE TABLE ops.events(seq INTEGER PRIMARY KEY, phase TEXT, role TEXT,
                    day TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP);
            """)
            with db:
                for subject in range(1, 5):
                    name = f"合成档案{subject}"
                    db.execute("INSERT INTO accounts VALUES(?,?,0)", (subject, name))
                    db.executemany("INSERT INTO copies VALUES(?,?,?)", [
                        (subject, kind, name) for kind in ("INDEX", "CACHE")])
            yield root, db
    if root.exists():
        raise RuntimeError("CLEANUP")


def change(db, subject, outcome, approved_name=None):
    """主库执行即刻处置，恢复时也用此方法。在一笔事务内同步派生副本。"""
    if outcome == "CORRECT" and approved_name:
        db.execute("UPDATE accounts SET display_name=? WHERE id=? AND restricted=0",
                   (approved_name, subject))
        db.execute("UPDATE copies SET display_name=? WHERE id=?", (approved_name, subject))
    elif outcome in ("RESTRICT", "ERASE"):
        db.execute("DELETE FROM copies WHERE id=?", (subject,))
        if outcome == "RESTRICT":
            db.execute("UPDATE accounts SET restricted=1 WHERE id=?", (subject,))
        else:
            db.execute("DELETE FROM accounts WHERE id=?", (subject,))
    else:
        raise ValueError("ACTION")


def handle(db, subject, actor, action, *, approved=False, restriction=None, correction=None):
    """工单受理、核验、决定和处置。actor 为预先核验的主体，None 表示核验未通过。

    演练按一次请求同步完成。拒绝和待复核的工单留痕，不向调用者暴露他人字段。
    仅允许模拟审批通过的变更。已冻结记录必须另行解除冻结后才能转入删除。
    """
    with db:
        ticket = db.execute("INSERT INTO ops.tickets(subject,action,status) VALUES(?,?,'OPEN')",
                            (subject, action)).lastrowid
        row = db.execute("SELECT display_name,restricted FROM accounts WHERE id=?", (subject,)).fetchone()
        result, output = "DENY", {}
        if row and actor == subject and not row[1]:
            if action == "CORRECT" and approved and correction and correction.strip():
                result = "CORRECT"
            else:
                result, output = request(Entry(subject, row[0]), actor, action,
                                         deletion_approved=approved, restriction=restriction)
        if result in ("ERASE", "RESTRICT", "CORRECT"):
            change(db, subject, result, correction)
            # 更正值独立保管，后续删除时一并清走。决定序列只保留最小标识和处置类型。
            if result == "CORRECT":
                db.execute("INSERT OR REPLACE INTO ops.changes VALUES(?,?)", (subject, correction))
            elif result == "ERASE":
                db.execute("DELETE FROM ops.changes WHERE subject=?", (subject,))
            db.execute("INSERT INTO ops.decisions(subject,outcome) VALUES(?,?)", (subject, result))
        db.execute("""UPDATE ops.tickets SET status=?,
                    resolved=CASE WHEN ?='REVIEW' THEN NULL ELSE CURRENT_TIMESTAMP END WHERE id=?""",
                   (result, result, ticket))
    return result, output


def snapshot(root, db):
    """仅备份主库。先登记备份内容摘要，恢复时由调用方另行提供这个检查点。"""
    with closing(sqlite3.connect(root / "old.db")) as old:
        db.backup(old)
    return hashlib.sha256((root / "old.db").read_bytes()).hexdigest()


def decisions(db):
    """从快照外取连续操作和仍需保留的更正值。用只读顺序生成可复算检查点。"""
    rows = db.execute("SELECT * FROM ops.decisions ORDER BY seq").fetchall()
    names = db.execute("SELECT * FROM ops.changes ORDER BY subject").fetchall()
    digest = hashlib.sha256(json.dumps([rows, names]).encode()).hexdigest()
    return rows, dict(names), digest


def restore(root, db, expected_snapshot, expected_decisions):
    """先在隔离库核查快照和每项决定，再核对所有表，全部通过后才输出恢复副本。

    快照之后可能先更正、后删除，应优先执行最终删除，不能从古老副本复制更正值。
    本机只模拟既知检查点和独立复核，未实现外部签批、异地保管或生产切流。
    """
    old = root / "old.db"
    if hashlib.sha256(old.read_bytes()).hexdigest() != expected_snapshot:
        raise ValueError("SNAPSHOT")
    rows, names, digest = decisions(db)
    if digest != expected_decisions:
        raise ValueError("CHECKPOINT")
    # 新实例每次只允许一次成功发布。失败的临时库不会作为可用副本暴露。
    ready = root / "ready.db"
    if ready.exists():
        raise ValueError("ALREADY_RELEASED")
    pending = root / "pending.db"
    with closing(sqlite3.connect(pending)) as restored:
        with closing(sqlite3.connect(old.as_uri() + "?mode=ro", uri=True)) as source:
            source.backup(restored)
        with restored:
            final = {}
            for index, (seq, subject, outcome) in enumerate(rows, 1):
                if seq != index or outcome not in ("ERASE", "CORRECT", "RESTRICT"):
                    raise ValueError("DECISION")
                if not restored.execute("SELECT 1 FROM accounts WHERE id=?", (subject,)).fetchone():
                    raise ValueError("SUBJECT")
                if final.get(subject) in ("ERASE", "RESTRICT"):
                    raise ValueError("TERMINAL")
                final[subject] = outcome
            for subject, outcome in final.items():
                if subject in names:
                    change(restored, subject, "CORRECT", names[subject])
                if outcome != "CORRECT":
                    change(restored, subject, outcome)
                elif subject not in names:
                    raise ValueError("MISSING_CORRECTION")
            # 演练保留源库供独立比对。实际灾备中需要另行提供可信的数据基线。
            for sql in ("SELECT * FROM accounts ORDER BY id", "SELECT * FROM copies ORDER BY id, kind"):
                if db.execute(sql).fetchall() != restored.execute(sql).fetchall():
                    raise ValueError("DIVERGED")
    pending.rename(ready)
    return len(rows)


FIRST = date(2026, 3, 1)
LAST = date(2026, 9, 1)
DAYS = tuple(FIRST + timedelta(days=i) for i in range((LAST - FIRST).days + 1))


def write_day(file, data):
    """排他创建私有日档，防止覆盖。只操作演练新建的私有子目录。"""
    with file.open("xb") as stream:
        file.chmod(0o600)
        stream.write(data)


def archives(root):
    """生成 UTC 五列合成日档和独立副本。清单来自预设样本，不从被检文件反推。"""
    primary, replica = root / "daily", root / "replica"
    primary.mkdir(mode=0o700)
    replica.mkdir(mode=0o700)
    manifest = {}
    for i, day in enumerate(DAYS):
        # 时间、UUID、业务分组、方法、状态。标识只在生成器内用于检查重复。
        data = (f"{day}T00:00:00Z\t{UUID(int=2*i+1)}\tAUTH\tPOST\t200\n"
                f"{day}T23:59:59Z\t{UUID(int=2*i+2)}\tFILE\tGET\t403\n").encode("ascii")
        manifest[day] = hashlib.sha256(data).hexdigest()
        for folder in (primary, replica):
            write_day(folder / f"{day}.tsv", data)
    return manifest


def verify_archive(root, manifest):
    """核对固定日历、实际行数、字段、权限、摘要和全窗口标识唯一性，不返回原始日志。"""
    directory = root / "daily"
    if set(manifest) != set(DAYS) or S_IMODE(directory.stat().st_mode) != 0o700:
        raise ValueError("CATALOG")
    seen = set()
    for day in DAYS:
        file = directory / f"{day}.tsv"
        if not file.is_file() or file.is_symlink():
            raise ValueError("GAP")
        if S_IMODE(file.stat().st_mode) != 0o600:
            raise ValueError("MODE")
        data = file.read_bytes()
        lines = data.decode("ascii").splitlines()
        if len(lines) != 2:
            raise ValueError("COUNT")
        for line in lines:
            stamp, trace, group, method, status = line.split("\t")
            at = datetime.fromisoformat(stamp)
            if at.tzinfo != UTC or at.date() != day or UUID(trace) in seen:
                raise ValueError("STAMP")
            if (group, method, status) not in (("AUTH", "POST", "200"), ("FILE", "GET", "403")):
                raise ValueError("FIELDS")
            seen.add(UUID(trace))
        if hashlib.sha256(data).hexdigest() != manifest[day]:
            raise ValueError("DIGEST")
    return len(seen)


def initial_report(drill_time, operator, level):
    """仅演算较大以上事件的首报路径和最晚时刻。实际处置需立即研判并尽早报告。

    时间基于发现或获知时刻。行业并行通道、报案、个人信息事件通知另判。
    主体类别只选取相互独立的练习样例。未知或交叉情形立即转人复核，不能自动豁免。
    """
    rules = {"CII": (1, ("PROTECTION", "POLICE")),
             "CENTRAL": (2, ("DEPARTMENT",)),
             "OTHER": (4, ("PROVINCIAL",))}
    if operator not in rules or level not in ("较大", "重大", "特别重大") or drill_time.tzinfo is None:
        raise ValueError("NEEDS_REVIEW")
    hours, recipients = rules[operator]
    return recipients, drill_time + timedelta(hours=hours)


def respond(root, db, manifest):
    """模拟检测单日缺档、暂停清理、核对副本、修复及复盘。失败停留在已记录阶段。

    角色名为情境分工。报告与告知仅演练研判节点，不发消息、不改变应用的工作状态。
    """
    def record(phase, role):
        with db:
            db.execute("INSERT INTO ops.events(phase,role,day) VALUES(?,?,?)",
                       (phase, role, day.isoformat()))

    before = {file.stem for file in (root / "daily").glob("*.tsv")}
    missing = [d for d in DAYS if not (root / "daily" / f"{d}.tsv").exists()]
    if len(missing) != 1:
        raise ValueError("SINGLE_GAP_REQUIRED")
    day = missing[0]
    record("DETECTED", "MONITOR")
    if review(day, LAST + timedelta(days=365), "NETWORK", hold=True) != "HOLD":
        raise ValueError("HOLD")
    record("HOLD", "RESPONDER")
    # 缺少日档本身不代表达到较大事件。独立的首报卡测试覆盖不同组织的升级路径。
    record("REPORT_DECISION_DRILL_ONLY", "PRIVACY")
    data = (root / "replica" / f"{day}.tsv").read_bytes()
    if hashlib.sha256(data).hexdigest() != manifest[day]:
        raise ValueError("REPLICA")
    write_day(root / "daily" / f"{day}.tsv", data)
    record("RESTORED", "OPERATOR")
    count = verify_archive(root, manifest)
    record("RECHECKED", "REVIEWER")
    # 复盘验证次日对账规则能直接定位缺档日，不允许仅因修好当日日档就关闭事件。
    inventory = {file.stem for file in (root / "daily").glob("*.tsv")}
    expected = {item.isoformat() for item in DAYS}
    if inventory != expected or inventory - before != {day.isoformat()}:
        raise ValueError("RECONCILIATION")
    record("REVIEW_DAILY_RECONCILIATION", "RESPONDER")
    record("CLOSED", "REVIEWER")
    return count
