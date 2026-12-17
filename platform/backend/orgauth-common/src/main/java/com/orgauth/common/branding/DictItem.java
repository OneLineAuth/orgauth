package com.orgauth.common.branding;

/**
 * 字典项（v1.5 P3）：{@code value} 是接口里的机器值，{@code label} 是展示文案。
 * 字典由后端配置返回后，前端只负责渲染——换一种叫法不需要改前端代码。
 */
public record DictItem(String value, String label) {
}
