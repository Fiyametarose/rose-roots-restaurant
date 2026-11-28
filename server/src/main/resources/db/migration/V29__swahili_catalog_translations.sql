ALTER TABLE catalog_translation DROP CONSTRAINT catalog_translation_locale_check;
ALTER TABLE catalog_translation ADD CONSTRAINT catalog_translation_locale_check CHECK (locale IN ('am','ar','sw'));
