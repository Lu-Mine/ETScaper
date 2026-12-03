"""Focused smoke test for the scoring port; runnable with python -m ets100.tests_scoring."""

from dataclasses import dataclass
import sys
import xml.etree.ElementTree as ET

from .scoring import (
    _JavaRandom,
    allocate_by_section_targets,
    allocate_section_scores,
    allocate_with_listening_bias,
    build_score_detail,
    calc_target_ise_scores_by_full,
    classify_question_type,
    describe_section_granularity,
    format2,
    generate_score_xml,
    group_questions_into_sections,
    map_official_res_to_questions,
    parse_official_res,
    profile_for_ise,
    reconcile_ise_scores_to_target,
    round2,
)


@dataclass
class Question:
    entity_id: str
    section_caption: str
    section_order: int
    point: float
    category: str
    type_name: str
    options: list[str]


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")

    questions = [
        Question(f"choice-{index}", "听后选择", 0, 1.0, "choose", "听后选择", ["A", "B", "C", "D"])
        for index in range(5)
    ] + [
        Question(f"oral-{index}", "模仿朗读", 1, 5.0, "read_sentence", "模仿朗读", [])
        for index in range(5)
    ]
    full_points = [question.point for question in questions]
    objective_flags = [
        classify_question_type(question.category, question.type_name, question.options)[1]
        for question in questions
    ]
    assert objective_flags == [True] * 5 + [False] * 5
    target_total = sum(full_points) * 0.90

    ise_scores, awarded_scores = calc_target_ise_scores_by_full(
        90.0, full_points, objective_flags, seed=1
    )
    ise_scores, awarded_scores = reconcile_ise_scores_to_target(
        ise_scores, awarded_scores, full_points, target_total, objective_flags
    )

    objective_awards = awarded_scores[:5]
    objective_valid = all(score in (0.0, full_points[index]) for index, score in enumerate(objective_awards))
    awarded_total = sum(awarded_scores)
    assert abs(awarded_total - target_total) <= 0.01, (awarded_total, target_total, awarded_scores)
    assert objective_valid, objective_awards
    print(f"awarded_scores={awarded_scores}")
    print(f"awarded_total={awarded_total:.2f}; target_total={target_total:.2f}")
    print(f"objective_awards={objective_awards}; valid={objective_valid}")

    score_detail = build_score_detail(4.25, "choose", "B", "choice-17")
    print(f"build_score_detail={score_detail}")

    xml_text = generate_score_xml(
        'The quick <brown> fox & the "slow" dog.',
        profile_for_ise(4.25),
        "read_sentence",
        seed=20250308,
    )
    ET.fromstring(xml_text)
    print("generate_score_xml (完整输出，最多 30 行):")
    print("\n".join(xml_text.splitlines()[:30]))
    print("XML parse: OK")

    assert len(ise_scores) == len(awarded_scores) == len(questions) == 10
    assert all(len(question.options) == 4 for question in questions[:5])
    assert all(question.point == 5.0 for question in questions[5:])

    rng = _JavaRandom(20250308)
    expected_random = [0.5215262719375248, 0.43430749963847703, 0.8362629482854744]
    assert [rng.next_double() for _ in expected_random] == expected_random
    int_rng = _JavaRandom(20250308)
    assert [int_rng.next_int(7) for _ in range(5)] == [3, 3, 0, 5, 0]
    gaussian_rng = _JavaRandom(20250308)
    expected_gaussian = [0.8760269679917175, -2.673403089885757, 0.25699999817030283]
    assert all(
        abs(gaussian_rng.next_gaussian() - expected) < 1e-15
        for expected in expected_gaussian
    )

    official = parse_official_res({
        "exam_type_list": [{
            "exam_type_name": "听后选择",
            "exam_type_collect": "collector.choose",
            "exam_list": [{"question_list": [
                {"question_score": 2.0, "question_count": 2, "question_order": 3},
            ]}],
        }],
    })
    mapped = map_official_res_to_questions(official, questions[:2])
    assert mapped == {
        "available": True,
        "points": [1.0, 1.0],
        "orders": [3, 4],
        "mode": "positional",
        "legacy_match": False,
    }
    print(f"official_mapping={mapped}")
    assert round2(-0.001) == 0.0
    assert format2(-0.001) == "-0.00"

    # Section granularity & per-section allocation tests
    sh_questions = [
        Question(f"a-{i}", "Section A", 0, 1.0, "choose", "听短对话选答案", ["A", "B"])
        for i in range(4)
    ] + [
        Question(f"b-{i}", "Section B", 1, 1.5, "choose", "听长对话选答案", ["A", "B", "C"])
        for i in range(4)
    ] + [
        Question("r-0", "朗读句子 1", 2, 0.5, "read_sentence", "朗读句子", []),
        Question("r-1", "朗读句子 2", 3, 0.5, "read_sentence", "朗读句子", []),
        Question("p-0", "简述和回答", 4, 1.25, "read_sentence", "简述和回答", []),
        Question("p-1", "简述和回答", 4, 1.25, "read_sentence", "简述和回答", []),
    ]
    sh_points = [q.point for q in sh_questions]
    sh_flags = [classify_question_type(q.category, q.type_name, q.options)[1] for q in sh_questions]
    sections = group_questions_into_sections(sh_questions, sh_points, sh_flags)
    assert len(sections) == 4, sections
    assert sections[0]["name"] == "Section A" and sections[0]["kind"] == "objective" and sections[0]["granularity"] == 1.0
    assert sections[0]["valid_scores"] == [0.0, 1.0, 2.0, 3.0, 4.0]
    assert sections[1]["name"] == "Section B" and sections[1]["kind"] == "objective" and sections[1]["granularity"] == 1.5
    assert sections[1]["valid_scores"] == [0.0, 1.5, 3.0, 4.5, 6.0]
    assert sections[2]["name"] == "朗读句子" and sections[2]["kind"] == "oral" and sections[2]["granularity"] == 0.125
    assert sections[2]["max_score"] == 1.0 and 0.375 in sections[2]["valid_scores"]
    assert sections[3]["name"] == "简述和回答" and sections[3]["kind"] == "oral" and sections[3]["max_score"] == 2.5

    # Mixed-point objective subset-sum test
    mixed_obj = describe_section_granularity([1.0, 2.0, 2.0], [True, True, True])
    assert mixed_obj["valid_scores"] == [0.0, 1.0, 2.0, 3.0, 4.0, 5.0]
    sub_ise, sub_aw = allocate_section_scores(3.0, [1.0, 2.0, 2.0], [True, True, True], seed=7)
    assert round2(sum(sub_aw)) == 3.0 and all(s in (0.0, 1.0, 2.0) for s in sub_aw)

    # Multi-section target allocation test
    targets = [
        {"index": 0, "name": "Section A", "target_score": 3.0, "max_score": 4.0, "question_indices": [0, 1, 2, 3]},
        {"index": 1, "name": "Section B", "target_score": 4.5, "max_score": 6.0, "question_indices": [4, 5, 6, 7]},
        {"index": 2, "name": "朗读句子", "target_score": 0.75, "max_score": 1.0, "question_indices": [8, 9]},
        {"index": 3, "name": "简述和回答", "target_score": 2.25, "max_score": 2.5, "question_indices": [10, 11]},
    ]
    ise_all, aw_all, summary = allocate_by_section_targets(
        sh_questions, targets, sh_points, sh_flags, default_ratio=0.95, seed=42
    )
    assert len(ise_all) == len(aw_all) == len(sh_questions)
    assert round2(sum(aw_all[:4])) == 3.0 and all(v in (0.0, 1.0) for v in aw_all[:4])
    assert round2(sum(aw_all[4:8])) == 4.5 and all(v in (0.0, 1.5) for v in aw_all[4:8])
    assert abs(sum(aw_all[8:10]) - 0.75) <= 0.02
    assert abs(sum(aw_all[10:12]) - 2.25) <= 0.02
    assert [s["awarded_score"] for s in summary][:2] == [3.0, 4.5]
    print("section granularity & allocation: OK")

    # 听力做得好：上海卷按 1 分 / 1.5 分题分档，缺口留给口语大题
    listen_questions = [
        Question(f"sa-{i}", "Section A", 0, 1.0, "choose", "听短对话选答案", ["A", "B"])
        for i in range(6)
    ] + [
        Question(f"sb-{i}", "Section B", 1, 1.5, "choose", "听长对话选答案", ["A", "B", "C"])
        for i in range(4)
    ] + [
        Question(f"pic-{i}", "图片描述", 2, 1.5, "read_sentence", "图片描述", [])
        for i in range(2)
    ]
    listen_points = [q.point for q in listen_questions]
    listen_flags = [
        classify_question_type(q.category, q.type_name, q.options)[1] for q in listen_questions
    ]
    listen_total = round2(sum(listen_points))
    assert listen_total == 15.0

    for rate, expected_loss, expected_listening in (
        (95.0, 0.0, 12.0),
        (88.0, 1.0, 11.0),
        (82.0, 1.5, 10.5),
        (72.0, 2.5, 9.5),
    ):
        target = round2(listen_total * rate / 100.0)
        ise_l, aw_l, info = allocate_with_listening_bias(
            questions=listen_questions,
            full_points=listen_points,
            objective_flags=listen_flags,
            target_total=target,
            target_rate_percent=rate,
            is_shanghai=True,
            seed=11,
        )
        assert info["applied"] is True and info["sections"] == ["Section A", "Section B"], info
        assert info["loss_points"] == expected_loss, (rate, info)
        assert info["score"] == expected_listening, (rate, info)
        assert len(info["lost_orders"]) in ((0,) if not expected_loss else (1, 2)), info
        # 口语题官方档位是 0.125 分，剩余目标只能落到最近档位（误差 ≤ 0.125）
        assert abs(round2(sum(aw_l)) - target) <= 0.13, (rate, aw_l, target)
        assert all(aw_l[i] in (0.0, listen_points[i]) for i in range(10)), aw_l

    # 目标分低到听力保不住时，缺口只能落回听力，总分仍向目标收敛
    low_target = 7.5
    _, aw_low, info_low = allocate_with_listening_bias(
        questions=listen_questions,
        full_points=listen_points,
        objective_flags=listen_flags,
        target_total=low_target,
        target_rate_percent=50.0,
        is_shanghai=True,
        seed=11,
    )
    assert info_low["applied"] is True and info_low["loss_points"] > 2.5, info_low
    assert abs(round2(sum(aw_low)) - low_target) <= 0.13, aw_low

    # 非上海卷：统一只错一道听力题（随机）
    plain_questions = [
        Question(f"lc-{i}", "听后选择", 0, 1.0, "choose", "听后选择", ["A", "B"])
        for i in range(5)
    ] + [
        Question(f"la-{i}", "听后回答", 1, 2.5, "read_sentence", "听后回答", [])
        for i in range(4)
    ]
    plain_points = [q.point for q in plain_questions]
    plain_flags = [
        classify_question_type(q.category, q.type_name, q.options)[1] for q in plain_questions
    ]
    plain_target = round2(sum(plain_points) * 0.8)
    _, aw_plain, info_plain = allocate_with_listening_bias(
        questions=plain_questions,
        full_points=plain_points,
        objective_flags=plain_flags,
        target_total=plain_target,
        target_rate_percent=80.0,
        is_shanghai=False,
        seed=5,
    )
    assert info_plain["sections"] == ["听后选择"], info_plain
    assert len(info_plain["lost_orders"]) == 1 and info_plain["lost_orders"][0] <= 5, info_plain
    assert info_plain["loss_points"] == 1.0 and info_plain["score"] == 4.0, info_plain
    assert abs(round2(sum(aw_plain)) - plain_target) <= 0.02, (aw_plain, plain_target)
    print("listening bias: OK")


if __name__ == "__main__":
    main()
