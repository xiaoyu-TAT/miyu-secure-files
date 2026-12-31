package com.miyu.backend.search.engine;

import java.util.UUID;

/**
 * 按“处理批次 + 片段编号”定位的候选。分数只决定本次检索顺序，不代表答案正确率。
 * 调用方返回摘录或引用前，仍须重新核实文件版本和当前用户的读取资格。
 */
public record Hit(UUID generation, Part part, double score) {
    @Override public String toString() {
        return "Hit[generation=" + generation + ", number=" + part.number() + "]";
    }
}
