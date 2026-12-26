import tempfile
import unittest
from pathlib import Path
from xml.dom import minidom

from fill import TranslationUnavailable, apply, content, mask, nodes, plan, restore


class TranslationTest(unittest.TestCase):
    def test_formatting(self):
        source = '<b>%1$s</b> %2$d %s \\n https://example.com @string/foo'
        masked, tokens = mask(source)
        self.assertEqual(source, restore(masked, tokens))
        with self.assertRaises(ValueError):
            restore(masked.replace('__SHEVERY_TOKEN_0__', ''), tokens)
        with self.assertRaises(ValueError):
            restore(masked + ' %s', tokens)
        with self.assertRaises(ValueError):
            restore(masked.replace('__SHEVERY_TOKEN_0__', 'TEMP')
                    .replace('__SHEVERY_TOKEN_2__', '__SHEVERY_TOKEN_0__').replace('TEMP', '__SHEVERY_TOKEN_2__'), tokens)
        self.assertEqual(r"l\'utilisateur", restore("l'utilisateur", []))

    def test_only_missing_existing_locales(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            res = root / 'manager/src/main/res'
            def write(folder, name, value):
                p = res / folder / name
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(value)
            write('values', 'strings.xml', '''<resources>
                <string name="old">Old</string><string name="new">New %1$s</string>
                <string name="empty">Empty</string><string name="brand" translatable="false">Shevery</string>
                <plurals name="count"><item quantity="one">%d item</item><item quantity="other">%d items</item></plurals>
                <string-array name="array"><item>@string/old</item></string-array>
            </resources>''')
            write('values-fr', 'strings.xml', '<resources><string name="old">Ancien</string><string name="empty"/></resources>')
            write('values-night', 'theme.xml', '<resources><string name="old">Night</string></resources>')
            write('values-b+kk+Latn', 'strings.xml', '<resources><string name="old">Eski</string></resources>')
            write('values-v31', 'theme.xml', '<resources><string name="old">API</string></resources>')
            before = sorted(p.name for p in res.iterdir())
            def fake(locale, entries):
                return {k: 'Translated ' + v['text'] for k, v in entries.items()}
            self.assertEqual(10, len(list(plan(root))))
            self.assertEqual(10, apply(root, fake, 100))
            self.assertEqual([], list(plan(root)))
            self.assertEqual(before, sorted(p.name for p in res.iterdir()))
            for folder, old in [('values-fr', 'Ancien'), ('values-b+kk+Latn', 'Eski')]:
                localized = nodes(res / folder)
                self.assertEqual(old, content(localized['string', 'old'][1]))
                self.assertNotIn(('string', 'brand'), localized)
                self.assertIn('%1$s', content(localized['string', 'new'][1]))
                self.assertEqual('@string/old', content(localized['string-array', 'array'][1].getElementsByTagName('item')[0]))
            self.assertEqual(0, apply(root, fake, 100))

    def test_invalid_output_does_not_write(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            res = root / 'app/src/main/res'
            for f, value in [('values', '<string name="a">Hi %s</string>'),
                             ('values-fr', '<string name="b">Bonjour</string>')]:
                folder = res / f
                folder.mkdir(parents=True)
                (folder / 'strings.xml').write_text('<resources>' + value + '</resources>')
            self.assertEqual(0, apply(root, lambda _, entries: {k: 'Broken' for k in entries}, 100))
            self.assertFalse((res / 'values-fr/auto_translations.xml').exists())

    def test_quota_failure_keeps_completed_resources(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            res = root / 'app/src/main/res'
            for lang in ['values', 'values-fr']:
                (res / lang).mkdir(parents=True)
            (res / 'values/strings.xml').write_text('<resources>' + ''.join(
                f'<string name="label_{i}">Label {i}</string>' for i in range(40)) + '</resources>')
            (res / 'values-fr/strings.xml').write_text('<resources><string name="old">Ancien</string></resources>')
            calls = 0
            def fake(locale, entries):
                nonlocal calls
                calls += 1
                if calls == 2:
                    raise TranslationUnavailable("Quota")
                return {k: 'Texte ' + v['text'] for k, v in entries.items()}
            self.assertEqual(25, apply(root, fake, 100))
            self.assertEqual(15, len(list(plan(root))))


if __name__ == '__main__':
    unittest.main()
