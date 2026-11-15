"""Local fixture and synthetic regression tests: python -m ets100.tests_paper."""

from collections import Counter
import json
import os
from pathlib import Path
import tempfile

from .paper import Paper, generate_questions, parse_paper_dir


ROOT = Path(__file__).resolve().parents[3] / "上游客户端" / "ets读取"


def _write(path: Path, name: str, value: object) -> None:
    path.mkdir(parents=True, exist_ok=True)
    (path / name).write_text(json.dumps(value, ensure_ascii=False), encoding="utf-8")


def _synthetic_tests() -> None:
    with tempfile.TemporaryDirectory(dir=os.environ.get("PI_SCRATCH_DIR")) as tmp:
        root = Path(tmp)
        # ctrl structure fallback, metadata stid, content2 answer supplementation.
        _write(root / "a", "content.json", {"info": {"question": [{"ask": "ets_th1 <p>First</p><p>line\u200b</p>"}]}})
        _write(root / "a", "content2.json", {"info": {"question": [{"std": [{"value": "answer<br>second"}]}]}})
        _write(root / "a", "info.json", [{"code_id": "stid", "code_value": "100"}])
        _write(root / "a", "ctrl.json", {"structure_type": "collector.dialogue", "point": 2.5})
        paper = parse_paper_dir(str(root))
        assert len(paper.questions) == 1
        q = paper.questions[0]
        assert (q.question_text, q.answers, q.entity_id, q.point, q.sync_order) == (
            "First\nline", ["answer\nsecond"], "100", 2.5, 1)
        assert generate_questions(paper) == generate_questions(Paper(questions=generate_questions(paper)))

    with tempfile.TemporaryDirectory(dir=os.environ.get("PI_SCRATCH_DIR")) as tmp:
        root = Path(tmp)
        _write(root / "q", "content.json", {"structure_type": "collector.choose", "info": {
            "stid": "800", "xtlist": [
                {"xt_nr": "ets_th1 Choose", "answer": "B", "xxlist": [
                    {"xx_mc": "A", "xx_nr": "No", "id": "a-id"},
                    {"xx_mc": "B", "xx_nr": "Yes", "id": "b-id"}]},
                {"xt_nr": "ets_th2 Next", "answer": "A"}]}})
        template = {"set_score": "3", "exam_type_list": [{"exam_type_name": "听后选择",
            "exam_type_collect": "collector.choose", "exam_list": [{"exam_id": "{{st1}}",
            "question_list": [{"question_order": "3", "question_count": "2", "question_score": "3"}]}]}]}
        paper = parse_paper_dir(str(root), template)
        assert paper.res_json == template and paper.total_score == 3
        assert [(q.entity_id, q.point, q.sync_order) for q in paper.questions] == [
            ("800", 1.5, 3), ("800", 1.5, 4)]
        assert paper.questions[0].choose == "B" and paper.questions[0].choose_id == "b-id"
        assert paper.questions[0].options == ["A. No", "B. Yes"]
        template["exam_type_list"][0]["exam_list"].append({
            "exam_id": "{{st2}}", "question_list": [{"question_order": "8", "question_score": "9"}]})
        ambiguous = parse_paper_dir(str(root), template)
        assert [(q.point, q.sync_order) for q in ambiguous.questions] == [(1.0, 1), (1.0, 2)]

    with tempfile.TemporaryDirectory(dir=os.environ.get("PI_SCRATCH_DIR")) as tmp:
        root = Path(tmp)
        structures = [
            ("collector.read", {"value": "Reading"}),
            ("collector.role", {"question": [{"ask": "ets_th1 Ask<br>choices", "askaudio": "q.mp3", "std": [{"value": "Yes"}]}]}),
            ("collector.role", {"question": [{"ask": "Question", "askaudio": "q.mp3", "std": [{"value": "Answer"}]}]}),
            ("collector.picture", {"topic": "Topic", "std": [{"value": "Retell"}]}),
            ("collector.role", {"question": [{"ask": "你好吗？", "std": [{"value": "How are you?"}]}]}),
            ("collector.role", {"question": [{"ask": "ets_th1 Ask<br>choices", "askaudio": "q.mp3", "std": [{"value": "Yes"}]}]}),
            ("collector.role", {"question": [{"ask": "ets_th1 Ask<br>choices", "askaudio": "q.mp3", "std": [{"value": "Yes"}]}]}),
        ]
        for index, (structure, info) in enumerate(structures):
            _write(root / str(index), "content.json", {"structure_type": structure, "info": {"stid": str(100 + index), **info}})
        paper = parse_paper_dir(str(root))
        assert paper.region == "广东初中" and paper.res_json is None
        assert {q.type_name for q in paper.questions} == {"模仿朗读", "听选信息", "回答问题", "信息转述", "询问信息"}
        assert all(q.point == 1 for q in paper.questions)
        assert all(q.entity_id and q.sync_order > 0 for q in paper.questions)

    with tempfile.TemporaryDirectory(dir=os.environ.get("PI_SCRATCH_DIR")) as tmp:
        root = Path(tmp)
        structures = [
            ("collector.fill", {"std": [{"xth": "15", "value": "Alpha"}, {"xth": "16", "value": "Beta"}]}),
            ("collector.dialogue", {"question": [{"ask": "Question?", "std": [{"value": "Answer"}]}]}),
            ("collector.picture", {"std": [{"value": "Retell"}]}),
            ("collector.read", {"value": "Read"}),
        ]
        for index, (structure, info) in enumerate(structures):
            _write(root / str(index), "content.json", {"structure_type": structure, "info": {"stid": str(100 + index), **info}})
        paper = parse_paper_dir(str(root))
        assert paper.region == "北京高中"
        assert [q.answers for q in paper.questions if q.category == "fill"] == [["Alpha"], ["Beta"]]
        assert all(q.is_choose for q in paper.questions if q.category == "fill")

    with tempfile.TemporaryDirectory(dir=os.environ.get("PI_SCRATCH_DIR")) as tmp:
        root = Path(tmp)
        _write(root, "content.json", {"structure_type": "collector.3q5a", "info": {
            "question": [{"ask": "Ask", "std": [{"value": "One"}, {"value": "Two"}]}]}})
        paper = parse_paper_dir(str(root))
        assert paper.region == "广东高中" and paper.questions[0].answers == ["One", "Two"]
        assert paper.questions[0].entity_id == ""

    with tempfile.TemporaryDirectory(dir=os.environ.get("PI_SCRATCH_DIR")) as tmp:
        root = Path(tmp)
        _write(root / "a", "content.json", {"category": "read_chapter", "info": {"stid": "100", "value": "Read"}})
        _write(root / "b", "content.json", {"structure_type": "collector.choose", "info": {
            "stid": "900", "xtlist": [{"xt_nr": "A?", "answer": "A"}, {"xt_nr": "B?", "answer": "B"}]}})
        _write(root / "b", "ctrl.json", [{"question_score": 2}, {"question_score": 3}])
        paper = parse_paper_dir(str(root))
        assert paper.region == "北京初中" and len(paper.questions) == 3
        assert [(q.entity_id, q.point) for q in paper.questions] == [("900", 2), ("900", 3), ("100", 1)]

    # A real content-only package, without the neighbouring template or ctrl.
    content_only = parse_paper_dir(str(ROOT / "北京初中resoure" / "01087533a728f9cd941b5b2efe99eab3"))
    assert len(content_only.questions) == 1 and content_only.questions[0].entity_id == "729069"
    assert content_only.questions[0].answers and content_only.res_json is None


def _check_sample(name: str, expected_count: int, expected_counts: dict[str, int], score: float) -> Paper:
    paper = parse_paper_dir(str(ROOT / f"{name}resoure"))
    assert paper.region == name and len(paper.questions) == expected_count
    assert dict(Counter(q.type_name for q in paper.questions)) == expected_counts
    assert paper.total_score == score
    assert paper.res_json is not None
    assert all(q.entity_id and q.sync_order > 0 and q.point > 0 for q in paper.questions)
    assert len({(q.entity_id, q.sync_order) for q in paper.questions}) == expected_count
    assert [q.order for q in paper.questions] == list(range(expected_count))
    assert generate_questions(paper) == paper.questions
    assert sum(q.point for q in paper.questions) == score
    source_ids = {}
    for file in (ROOT / f"{name}resoure").glob("*/content.json"):
        content = json.loads(file.read_text(encoding="utf-8-sig"))
        info = content.get("info", {})
        source_ids[str(info.get("stid", ""))] = info
    for q in paper.questions:
        assert q.entity_id in source_ids
        source = source_ids[q.entity_id]
        if q.category == "choose":
            item = source["xtlist"][q.sync_order - 1]
            assert q.choose == item["answer"] and q.answers == [item["answer"]]
        elif q.category == "role":
            item = source["question"][q.sync_order - 1]
            expected = item["std"][0]["value"].replace("</br>", "").strip()
            assert q.answers[0] == expected
        elif q.type_name in {"短文朗读", "模仿朗读"}:
            assert q.tts_text and q.is_oral
    assert all(not q.is_oral and q.is_choose for q in paper.questions if q.category == "choose")
    return paper


def _print_sample(paper: Paper) -> None:
    print(f"region={paper.region} total_score={paper.total_score} 题目数={len(paper.questions)} 分布={dict(Counter(q.type_name for q in paper.questions))}")
    for q in paper.questions:
        print(f"{q.order:02d} type_name={q.type_name} category={q.category} entity_id={q.entity_id} "
              f"answers={q.answers[:2]!r} choose={q.choose!r}")


def main() -> None:
    _synthetic_tests()
    beijing = _check_sample("北京初中", 14, {"听后选择": 6, "听后回答": 6, "听后转述": 1, "短文朗读": 1}, 40)
    guangdong = _check_sample("广东初中", 28, {"模仿朗读": 2, "听选信息": 12, "回答问题": 8, "信息转述": 2, "询问信息": 4}, 60)
    _print_sample(beijing)
    _print_sample(guangdong)
    print("合成边界测试、真实样例断言、幂等性：通过")


if __name__ == "__main__":
    main()
