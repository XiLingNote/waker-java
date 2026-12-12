package com.waker.runtime.media;

import java.util.Objects;

/**
 * Client abstraction for invoking backend AI image generation providers.
 */
public interface ImageGenerationClient {

    /**
     * Generates an image from the given text prompt.
     *
     * @param prompt     text description of the image to generate
     * @param size       optional target image dimensions (e.g. {@code 1024x1024})
     * @param properties image generation provider configuration
     * @return generated image binary payload and metadata
     */
    GeneratedImage generate(String prompt, String size, ImageGenerationProperties properties);

    /**
     * Immutable container for a generated image payload.
     */
    record GeneratedImage(byte[] bytes, String mimeType, String revisedPrompt) {

        public GeneratedImage {
            Objects.requireNonNull(bytes, "bytes must not be null");
            if (mimeType == null || mimeType.isBlank()) {
                mimeType = "image/png";
            } else {
                mimeType = mimeType.trim();
            }
            if (revisedPrompt != null && revisedPrompt.isBlank()) {
                revisedPrompt = null;
            }
        }
    }
}
