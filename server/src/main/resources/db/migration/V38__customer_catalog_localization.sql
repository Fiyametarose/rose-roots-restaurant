ALTER TABLE catalog_translation
    ADD COLUMN content jsonb NOT NULL DEFAULT '{}'::jsonb
    CHECK (jsonb_typeof(content) = 'object');

ALTER TABLE catalog_translation_audit
    ADD COLUMN content jsonb NOT NULL DEFAULT '{}'::jsonb
    CHECK (jsonb_typeof(content) = 'object');

UPDATE catalog_category
SET name = 'Main Dishes'
WHERE id = '00000000-0000-0000-0000-000000000002'
  AND name = 'Main Courses';

UPDATE catalog_category
SET name = 'Beverages'
WHERE id = '00000000-0000-0000-0000-000000000004'
  AND name = 'Drinks';

INSERT INTO catalog_translation (target_type, target_id, locale, name, description)
VALUES
    ('CATEGORY', '00000000-0000-0000-0000-000000000001', 'am', 'መክሰስ', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000001', 'ar', 'المقبلات', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000001', 'sw', 'Vitafunwa', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000002', 'am', 'ዋና ምግቦች', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000002', 'ar', 'الأطباق الرئيسية', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000002', 'sw', 'Vyakula Vikuu', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000003', 'am', 'ጣፋጭ ምግቦች', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000003', 'ar', 'الحلويات', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000003', 'sw', 'Vitindamlo', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000004', 'am', 'መጠጦች', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000004', 'ar', 'المشروبات', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000004', 'sw', 'Vinywaji', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000005', 'am', 'ትኩስ መጠጦች', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000005', 'ar', 'مشروبات ساخنة', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000005', 'sw', 'Vinywaji vya Moto', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000006', 'am', 'ቀዝቃዛ መጠጦች', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000006', 'ar', 'مشروبات باردة', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000006', 'sw', 'Vinywaji Baridi', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000007', 'am', 'ሚልክሼክ', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000007', 'ar', 'ميلك شيك', ''),
    ('CATEGORY', '00000000-0000-0000-0000-000000000007', 'sw', 'Shakes', '')
ON CONFLICT (target_type, target_id, locale) DO NOTHING;
