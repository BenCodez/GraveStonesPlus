import unittest
import yaml
from graves_to_mysql import export


class ExportTests(unittest.TestCase):
    def setUp(self):
        self.row = dict(UUID="aaaaaaaa-1111-2222-3333-444444444444", PlayerName="Alex",
                        World="bbbbbbbb-1111-2222-3333-444444444444", X=-12, Y=70, Z=0,
                        Time=17, EXP=4, Destroyed=False, DestroyedTime=0,
                        DeathMessage="雪'\\", GraveDisplayType="CHEST", ItemsEncoded="rO0ABQ==")

    def test_identity_and_opaque_payload(self):
        broken = dict(self.row, Destroyed=True, DestroyedTime=19, Time=18)
        count, sql = export(yaml.safe_dump(dict(graves=[self.row], brokengraves=[broken])))
        self.assertEqual(count, 2)
        self.assertEqual(sql.count("INSERT INTO"), 1)
        self.assertIn(self.row["DeathMessage"].encode().hex(), sql)
        self.assertIn(self.row["ItemsEncoded"].encode().hex(), sql)
        self.assertNotIn("UPDATE", sql)

    def test_rejects_duplicates_damage_and_mismatches(self):
        for rows in ([self.row, self.row], [dict(self.row, ItemsEncoded="bad")],
                     [dict(self.row, Destroyed=True)], [dict(self.row, Items={})],
                     [dict(self.row, X=2**31)]):
            with self.assertRaises(ValueError):
                export(yaml.safe_dump(dict(graves=rows)))
        with self.assertRaises(ValueError):
            export("graves: []\ngraves: []")
