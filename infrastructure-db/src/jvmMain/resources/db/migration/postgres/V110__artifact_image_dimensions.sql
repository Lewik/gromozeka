ALTER TABLE artifacts
    ADD COLUMN image_pixel_width INTEGER,
    ADD COLUMN image_pixel_height INTEGER;

ALTER TABLE artifacts
    ADD CONSTRAINT artifacts_image_dimensions_pair
    CHECK (
        (image_pixel_width IS NULL AND image_pixel_height IS NULL)
        OR (
            image_pixel_width IS NOT NULL
            AND image_pixel_height IS NOT NULL
            AND image_pixel_width > 0
            AND image_pixel_height > 0
        )
    );
