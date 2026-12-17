package com.agentlab;

/**
 * 测试夹具用的载荷文本。
 *
 * <p>生成载荷必须是十六字段完整的 SWE-bench 实例记录（数据集实例 {@code data} 的形状）：
 * 判分任务的载荷由生成载荷拼出，缺字段会在建判分任务时被载荷校验器拒绝（400）。
 * 因此这里的夹具与真实载荷同形。
 */
final class TestPayloads {

    private TestPayloads() {
    }

    /** 生成任务的十六字段载荷（JSON 文本，可直接 cast 成 json 入库）。 */
    static String generate(String instanceId) {
        return "{\"instance_id\":\"" + instanceId + "\","
                + "\"image\":\"swebench/example:latest\","
                + "\"problem_statement\":\"issue text\","
                + "\"eval_script\":\"source /opt/miniconda3/bin/activate\","
                + "\"test_patch\":\"\","
                + "\"FAIL_TO_PASS\":[\"tests/test_x.py::test_ok\"],"
                + "\"PASS_TO_PASS\":[\"tests/test_x.py::test_keep\"],"
                + "\"repo\":\"astropy/astropy\","
                + "\"version\":\"4.3\","
                + "\"log_parser\":\"parse_log_astropy\","
                + "\"eval_type\":\"pass_and_fail\","
                + "\"base_commit\":\"d16bfe05a744909de4b27f5875fe0d4ed41ce607\","
                + "\"environment_setup_commit\":\"298ccb478e6bf092953bca67a3d29dc6c35f6752\","
                + "\"created_at\":\"2022-03-03T15:14:54Z\","
                + "\"difficulty\":\"15 min - 1 hour\","
                + "\"hints_text\":\"\"}";
    }
}
