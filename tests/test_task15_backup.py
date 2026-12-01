"""Fail-closed backup checks. Mocked Docker tests are not container evidence."""
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'scripts'))
import task15_offline_backup as backup


class BackupTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.folder=Path(self.tmp.name)
        self.manifest={'format':1,'mode':'offline-cold-volumes','mysqlImage':backup.MYSQL_IMAGE,'artifacts':{}}
        for name in ('mysql-data.tar','uploads.tar'):
            p=self.folder/name; p.write_bytes(b'fixture bytes, not a real tar')
            self.manifest['artifacts'][name]={'bytes':p.stat().st_size,'sha256':backup.digest(p)}
        self.seal()

    def seal(self):
        p=self.folder/'manifest.json'; p.write_text(json.dumps(self.manifest),encoding='utf-8')
        (self.folder/'COMPLETE').write_text(backup.digest(p),encoding='ascii')

    def test_valid_manifest(self):
        self.assertEqual(backup.validate(self.folder)['format'],1)

    def test_missing_marker(self):
        (self.folder/'COMPLETE').unlink()
        with self.assertRaises(OSError): backup.validate(self.folder)

    def test_manifest_corruption(self):
        (self.folder/'manifest.json').write_text('{}',encoding='utf-8')
        with self.assertRaises(ValueError): backup.validate(self.folder)

    def test_archive_corruption_before_docker(self):
        (self.folder/'uploads.tar').write_bytes(b'changed')
        with patch.object(backup,'command') as command,patch.object(backup,'transfer') as transfer:
            with self.assertRaises(ValueError): backup.restore('approval-task15-1234567890',self.folder)
            command.assert_not_called(); transfer.assert_not_called()

    def test_wrong_mysql_image(self):
        self.manifest['mysqlImage']='mysql:latest'; self.seal()
        with self.assertRaises(ValueError): backup.validate(self.folder)

    def test_incomplete_batch(self):
        del self.manifest['artifacts']['uploads.tar']; self.seal()
        with self.assertRaises(ValueError): backup.validate(self.folder)

    def test_unsafe_project_no_docker(self):
        with patch.object(backup,'command') as command:
            with self.assertRaises(ValueError): backup.check_project('production')
            command.assert_not_called()

    def test_running_project_refused(self):
        with patch.object(backup,'command',side_effect=['container','running']):
            with self.assertRaises(ValueError): backup.check_project('approval-task15-1234567890')

    def test_foreign_running_volume_user_refused(self):
        with patch.object(backup,'command',side_effect=[
                'container','exited','mysql',backup.MYSQL_IMAGE,'approval-task15-1234567890','foreign-container']):
            with self.assertRaisesRegex(ValueError,'running container'): backup.check_project('approval-task15-1234567890')

    def test_nonempty_destination_no_transfer(self):
        with patch.object(backup,'check_project',return_value={'mysql-data':'db','uploads':'files'}),\
             patch.object(backup,'command',return_value='NOT_EMPTY'),patch.object(backup,'transfer') as transfer:
            with self.assertRaises(ValueError): backup.restore('approval-task15-1234567890',self.folder)
            transfer.assert_not_called()

    def test_restore_checks_both_empty_before_transfer(self):
        with patch.object(backup,'check_project',return_value={'mysql-data':'db','uploads':'files'}),\
             patch.object(backup,'command',side_effect=['EMPTY','NOT_EMPTY']),patch.object(backup,'transfer') as transfer:
            with self.assertRaises(ValueError): backup.restore('approval-task15-1234567890',self.folder)
            transfer.assert_not_called()

    def test_restore_never_starts_containers(self):
        with patch.object(backup,'check_project',return_value={'mysql-data':'db','uploads':'files'}),\
             patch.object(backup,'command',return_value='EMPTY') as command,patch.object(backup,'transfer') as transfer:
            backup.restore('approval-task15-1234567890',self.folder)
            self.assertEqual(transfer.call_count,2)
            for call in command.call_args_list:
                self.assertNotIn('start',call.args[0]); self.assertNotIn('up',call.args[0])


if __name__=='__main__': unittest.main()
