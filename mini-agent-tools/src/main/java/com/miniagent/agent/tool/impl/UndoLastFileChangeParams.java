package com.miniagent.agent.tool.impl;

import com.miniagent.agent.tool.ToolParams;
import lombok.Data;
import lombok.EqualsAndHashCode;

/** Empty parameter object for the prepared undo effect. */
@Data
@EqualsAndHashCode(callSuper = true)
public final class UndoLastFileChangeParams extends ToolParams {
}
