package dev.alimov.telegram.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Describes a rich message to be sent. Exactly one of the fields {@code html} or {@code markdown} must be used.
 *
 * @param html                the content of the rich message described using HTML formatting
 * @param markdown            the content of the rich message described using Markdown formatting
 * @param isRtl               pass True if the rich message must be shown right-to-left
 * @param skipEntityDetection pass True to skip automatic detection of entities (e.g., URLs, email addresses,
 *                            username mentions, hashtags, cashtags, bot commands, or phone numbers) in the text
 * @see <a href="https://core.telegram.org/bots/api#inputrichmessage">Telegram Bot API - InputRichMessage</a>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record InputRichMessage(
        @JsonProperty("html") String html,
        @JsonProperty("markdown") String markdown,
        @JsonProperty("is_rtl") Boolean isRtl,
        @JsonProperty("skip_entity_detection") Boolean skipEntityDetection
) {
    public static InputRichMessage html(String html) {
        return new InputRichMessage(html, null, null, null);
    }

    public static InputRichMessage markdown(String markdown) {
        return new InputRichMessage(null, markdown, null, null);
    }
}
