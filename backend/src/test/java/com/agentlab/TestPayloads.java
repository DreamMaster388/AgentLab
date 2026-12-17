package com.agentlab;

/**
 * 测试夹具用的载荷文本。
 *
 * <p>生成载荷必须是八字段完整的 SWE-bench 实例运行集：判分任务的载荷由生成载荷拼出，
 * 缺字段会在建判分任务时被载荷校验器拒绝（400）。因此这里的夹具与真实载荷同形。
 */
final class TestPayloads {

    private TestPayloads() {
    }

    /** 生成任务的八字段载荷（JSON 文本，可直接 cast 成 json 入库）。 */
    static String generate(String instanceId) {
        return "{\"instance_id\":\"" + instanceId + "\","
                + "\"image\":\"swebench/example:latest\","
                + "\"problem_statement\":\"issue text\","
                + "\"eval_script\":\"source /opt/miniconda3/bin/activate\","
                + "\"test_patch\":\"\","
                + "\"test_files\":[],"
                + "\"FAIL_TO_PASS\":[\"tests/test_x.py::test_ok\"],"
                + "\"PASS_TO_PASS\":[\"tests/test_x.py::test_keep\"]}";
    }
}
