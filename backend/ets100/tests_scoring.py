"""Focused smoke test for the scoring port; runnable with python -m ets100.tests_scoring."""

from dataclasses import dataclass
import sys
import xml.etree.ElementTree as ET

from .scoring import (
    _JavaRandom,
    build_score_detail,
    calc_target_ise_scores_by_full,
    classify_question_type,
    format2,
    generate_score_xml,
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


if __name__ == "__main__":
    main()
