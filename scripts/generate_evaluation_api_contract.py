#!/usr/bin/env python3
"""Generate the evaluation HTTP contract from Spring MVC controller mappings."""

import json
import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parents[1]
API = ROOT / "src/main/java/com/example/raglab/api"
OUTPUT = ROOT / "evaluation-api-contract.json"
CONTROLLERS = {
    "EvaluationDatasetController": "M01_M02_DATASET_CASE",
    "EvaluationTaskController": "M03_M07_M08_TASK_RESULT_REVIEW",
    "EvaluationPolicyController": "M04_M05_M06_POLICY_ENGINE",
    "EvaluationAnalyticsController": "M09_M10_REPORT_COMPARISON",
    "EvaluationCaseDraftController": "M11_M12_M13_DRAFT_HISTORY_REGRESSION",
    "EvaluationGenerationController": "M14_M15_GENERATION",
    "EvaluationReviewQueueController": "M08_REVIEW_QUEUE",
    "ModelSettingsController": "M16_MODEL_MANAGEMENT",
}
MAPPING = re.compile(
    r"@(Get|Post|Put|Delete|Patch)Mapping(?:\((.*?)\))?\s*"
    r"(?:(?:@ResponseStatus\([^\n]*?\))\s*)?public\s+([^{};]+?)\s*\{",
    re.S,
)


def quoted_value(annotation):
    if not annotation:
        return ""
    match = re.search(r'"([^"\\]*(?:\\.[^"\\]*)*)"', annotation)
    return bytes(match.group(1), "utf-8").decode("unicode_escape") if match else ""


def required_parameters(signature):
    params = []
    for parameter in split_parameters(signature):
        annotation = re.search(r"@PathVariable(?:\(([^)]*)\))?", parameter)
        if annotation:
            explicit = re.search(r'"([^\"]+)"', annotation.group(1) or "")
            variable = parameter.strip().rsplit(" ", 1)[-1]
            params.append("path:" + (explicit.group(1) if explicit else variable))
        annotation = re.search(r"@RequestParam(?:\(([^)]*)\))?", parameter)
        if annotation:
            options = annotation.group(1) or ""
            name = re.search(r'\bname\s*=\s*"([^\"]+)"|\bvalue\s*=\s*"([^\"]+)"', options)
            variable = parameter.strip().rsplit(" ", 1)[-1]
            optional = re.search(r"\brequired\s*=\s*false\b", options) is not None
            has_default = re.search(r"\bdefaultValue\s*=", options) is not None
            required = not optional and not has_default
            if required:
                kind = "multipart" if "MultipartFile" in parameter else "query"
                resolved_name = next((value for value in name.groups() if value), variable) if name else variable
                params.append(kind + ":" + resolved_name)
        annotation = re.search(r"@RequestBody(?:\(([^)]*)\))?", parameter)
        if annotation and "required=false" not in (annotation.group(1) or ""):
            params.append("body")
        annotation = re.search(r"@RequestPart(?:\(([^)]*)\))?", parameter)
        if annotation:
            name = re.search(r'"([^\"]+)"', annotation.group(1) or "")
            params.append("multipart:" + (name.group(1) if name else "implicit"))
    return sorted(set(params))


def request_parameters(signature, annotation_name):
    """Extract Spring path/query parameters while retaining optionality and defaults."""
    result = []
    for parameter in split_parameters(signature):
        annotation = re.search(r"@" + annotation_name + r"(?:\(([^)]*)\))?", parameter)
        if not annotation:
            continue
        options = annotation.group(1) or ""
        name_match = re.search(r'\bname\s*=\s*"([^"]+)"|\bvalue\s*=\s*"([^"]+)"', options)
        default_match = re.search(r'\bdefaultValue\s*=\s*"([^"]*)"', options)
        required_match = re.search(r"\brequired\s*=\s*(true|false)", options)
        cleaned = (parameter[:annotation.start()] + parameter[annotation.end():]).strip()
        cleaned = re.sub(r"@\w+(?:\([^)]*\))?\s*", "", cleaned)
        pieces = cleaned.split()
        variable = pieces[-1] if pieces else "unknown"
        declared_name = next((value for value in name_match.groups() if value), variable) if name_match else variable
        required = required_match.group(1) != "false" if required_match else default_match is None
        result.append({
            "name": declared_name,
            "type": " ".join(pieces[:-1]),
            "required": required,
            "defaultValue": default_match.group(1) if default_match else None,
        })
    return result


def split_parameters(signature):
    """Split a Java parameter list without splitting annotation arguments or generic types."""
    result, current = [], []
    depth = 0
    for character in signature:
        if character == "," and depth == 0:
            result.append("".join(current).strip())
            current = []
            continue
        if character in "(<[":
            depth += 1
        elif character in ")>]":
            depth = max(0, depth - 1)
        current.append(character)
    if current:
        result.append("".join(current).strip())
    return result


def main():
    entries = []
    for controller, module in CONTROLLERS.items():
        source = API / f"{controller}.java"
        text = source.read_text(encoding="utf-8")
        base_match = re.search(r'@RequestMapping\("([^\"]*)"\)', text)
        if not base_match:
            raise SystemExit(f"Missing class RequestMapping: {source}")
        base = base_match.group(1).rstrip("/")
        for match in MAPPING.finditer(text):
            verb, annotation, declaration = match.groups()
            method_match = re.search(
                r"([A-Za-z_$][\w$]*)\s*\((.*)\)\s*(?:throws\s+[\w.$]+)?\s*$", declaration, re.S)
            if not method_match:
                raise SystemExit(f"Cannot parse method in {source}: {declaration[:160]}")
            method_name, parameters = method_match.groups()
            response_type = declaration[:method_match.start(1)].strip()
            method = verb.upper()
            path = base + (quoted_value(annotation) or "")
            path = re.sub(r"//+", "/", path)
            body_types = re.findall(r"@RequestBody(?:\([^)]*\))?\s*([\w.$<>?, ]+?)\s+\w+", parameters)
            multipart_types = re.findall(r"@RequestParam(?:\([^)]*\))?\s*MultipartFile\s+\w+", parameters)
            request_type = ",".join(x.strip() for x in body_types) or ("MultipartFile" if multipart_types else "None")
            if "," in request_type:
                request_type = "List<" + request_type.replace(",", ",") + ">"
            entries.append({
                "module": module,
                "controller": controller,
                "operation": method_name,
                "method": method,
                "path": path,
                "requestType": request_type,
                "responseType": response_type,
                "pathParameters": request_parameters(parameters, "PathVariable"),
                "queryParameters": request_parameters(parameters, "RequestParam"),
                "requiredParameters": required_parameters(parameters),
                "source": str(source.relative_to(ROOT)),
                "sourceLine": text.count("\n", 0, match.start()) + 1,
            })
    entries.sort(key=lambda item: (item["module"], item["path"], item["method"]))
    keys = [(entry["method"], entry["path"]) for entry in entries]
    if len(keys) != len(set(keys)):
        raise SystemExit("Duplicate method/path mapping in evaluation controllers")
    OUTPUT.write_text(json.dumps({"schemaVersion": 1, "sourceOfTruth": "Spring MVC controller annotations",
                                  "generatedAt": "SOURCE_DERIVED", "endpointCount": len(entries),
                                  "endpoints": entries}, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {len(entries)} mappings to {OUTPUT}")


if __name__ == "__main__":
    main()
