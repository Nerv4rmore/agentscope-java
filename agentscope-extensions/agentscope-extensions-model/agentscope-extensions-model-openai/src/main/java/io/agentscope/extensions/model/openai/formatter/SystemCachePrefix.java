/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.model.openai.formatter;

import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import java.util.ArrayList;
import java.util.List;

/** Breakpoints in the original flattened text. Never infer boundaries from user-supplied headings. */
record SystemCachePrefix(List<String> prefixes, String tail) {

    /** Return null to keep the original wire format. A configured prefix is an exact match only. */
    static SystemCachePrefix match(Msg msg, String text, String sharedPrefix) {
        if (sharedPrefix == null
                || sharedPrefix.isBlank()
                || msg.getRole() != MsgRole.SYSTEM
                || PromptCacheMetadata.directive(msg) != null
                || !text.startsWith(sharedPrefix)) {
            return null;
        }
        var blocks = msg.getContent();
        if (!blocks.stream().allMatch(TextBlock.class::isInstance)) {
            return null;
        }
        var metadata = msg.getMetadata();
        Object count =
                metadata == null
                        ? null
                        : metadata.get(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS);
        int sharedEnd = sharedPrefix.length();
        int stableEnd = sharedEnd;
        if (count != null) {
            // Harness marks the session-stable blocks preceding volatile runtime state.
            if (!(count instanceof Integer n) || n <= 0 || n >= blocks.size()) {
                return null;
            }
            stableEnd = n - 1; // extractTextContent joins blocks with a single newline.
            for (int i = 0; i < n; i++) {
                String block = ((TextBlock) blocks.get(i)).getText();
                if (block == null) return null;
                stableEnd += block.length();
            }
            if (stableEnd < sharedEnd
                    || stableEnd >= text.length()
                    || text.charAt(stableEnd) != '\n') {
                return null;
            }
        }
        List<String> parts = new ArrayList<>(2);
        parts.add(sharedPrefix);
        String session = text.substring(sharedEnd, stableEnd);
        if (!session.isBlank()) {
            parts.add(session);
        } else {
            stableEnd = sharedEnd;
        }
        return new SystemCachePrefix(parts, text.substring(stableEnd));
    }
}
