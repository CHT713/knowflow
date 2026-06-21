package com.cht.llm.rag.chunk;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.model.RagChunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MarkdownChunkerShortSectionTest {

    @Test
    void headingWindowPreservesShortSemanticHeadingSections() {
        RagProperties props = new RagProperties();
        props.getChunk().setStrategy("heading-window");
        props.getChunk().setMaxChars(800);
        props.getChunk().setOverlapChars(100);
        props.getChunk().setMinChars(80);
        MarkdownChunker chunker = new MarkdownChunker(props);
        String md = "# Spring Intro\n"
                + "A".repeat(740) + "\n"
                + "## IoC Principle\n"
                + "IoC means control inversion.\n"
                + "## Scope\n"
                + "Singleton shares one instance.\n"
                + "## DI\n"
                + "Constructor and setter injection.\n";

        List<RagChunk> chunks = chunker.chunk(12345L, md);

        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().equals("Spring Intro/IoC Principle")
                        && c.text().contains("IoC means control inversion.")),
                "Short but semantic heading sections must remain searchable.");
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().equals("Spring Intro/Scope")
                        && c.text().contains("Singleton shares one instance.")),
                "Short scope section must not be dropped by minChars.");
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().equals("Spring Intro/DI")
                        && c.text().contains("Constructor and setter injection.")),
                "Short dependency injection section must not be dropped by minChars.");
    }
}
