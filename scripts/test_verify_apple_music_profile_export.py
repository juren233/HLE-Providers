"""Regression checks for the original-DEX verifier; optional full APK mutation tests.
Copyright 2026 juren233. Licensed under the Apache License, Version 2.0.
"""
import copy
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from verify_apple_music_profiles import ApkDexContext, DexClass, DexField, DexMethod, DexParser, to_dex_type
from verify_apple_music_1607_members import verify_catalog_attributes_members
from verify_apple_music_profile_export import (
    matching_methods,
    verify_playlist_entity_members,
    verify_profile,
    verify_required_fields,
)


class SignatureTest(unittest.TestCase):
    def test_code_references_skip_payloads_and_decode_full_method_descriptors(self):
        parser = DexParser.__new__(DexParser)
        parser.strings = ['real', 'payload-is-not-code']
        parser.types = ['LExample;']
        parser.fields_info = [('LExample;', 'I', 'mode')]
        parser.methods_info = [('LExample;', 'load', 'VL', 'V', ['Ljava/lang/String;'])]
        # packed-switch data contains a fake const-string; it must not be scanned as code.
        units = [0x001a, 0, 0x0060, 0, 0x0067, 0, 0x006e, 0, 0,
                 0x001b, 0, 0, 0x0100, 1, 0x001a, 1, 0, 0,
                 0x0077, 0, 0, 0x000e]
        parser.data = bytes(16) + struct.pack('<HHHHII', 1, 0, 0, 0, 0, len(units)) + struct.pack(f'<{len(units)}H', *units)
        method = DexMethod('run', 'V', 'V', [], 1, code_offset=16, dex=parser)
        refs = parser.code_references(method)
        self.assertEqual({'real'}, refs['strings'])
        self.assertEqual({('LExample;', 'load', ('Ljava/lang/String;',), 'V')}, refs['methods'])
        self.assertEqual({('LExample;', 'mode', 'I', 0x60), ('LExample;', 'mode', 'I', 0x67)}, refs['fields'])

    def test_truncated_code_reference_is_rejected(self):
        parser = DexParser.__new__(DexParser)
        parser.data = bytes(16) + struct.pack('<HHHHIIH', 1, 0, 0, 0, 0, 1, 0x1a)
        with self.assertRaisesRegex(ValueError, 'Truncated DEX instruction'):
            parser.code_references(DexMethod('run', 'V', 'V', [], 1, code_offset=16, dex=parser))

    def test_static_synthetic_and_parameter_order_are_not_interchangeable(self):
        cls = DexClass('LExample;', None, [], 1, methods=[
            DexMethod('f', '', 'V', ['Ljava/lang/String;', 'I'], 1),
            DexMethod('f', '', 'V', ['I', 'Ljava/lang/String;'], 9),
            DexMethod('f', '', 'V', ['Ljava/lang/Object;'], 0x1041),
        ])
        class Context:
            def find_class(self, name):
                return cls if name == 'Example' else None
        target = dict(className='Example', methodName='f', parameterTypeNames=['java.lang.String', 'int'], isStatic=False)
        self.assertEqual(1, len(matching_methods(Context(), target)))
        self.assertEqual([], matching_methods(Context(), dict(target, isStatic=True)))
        bridge = dict(className='Example', methodName='f', parameterTypeNames=['java.lang.Object'])
        self.assertEqual([], matching_methods(Context(), bridge))
        self.assertEqual(1, len(matching_methods(Context(), dict(bridge, includeSynthetic=True))))


class RequiredFieldsContractTest(unittest.TestCase):
    @staticmethod
    def _context(classes):
        class Context:
            def find_class(self, name):
                return classes.get(name)
        return Context()

    def test_required_fields_pass_for_inherited_assignable_and_static_matches(self):
        base_callback = DexClass('Lcom/example/BaseCallback;', 'Ljava/lang/Object;', ['Lcom/example/Marker;'], 1)
        sub_callback = DexClass('Lcom/example/SubCallback;', 'Lcom/example/BaseCallback;', [], 1)
        super_owner = DexClass(
            'Lcom/example/BaseModel;',
            'Ljava/lang/Object;',
            [],
            1,
            fields=[DexField('cb', 'Lcom/example/SubCallback;', 1)],
        )
        owner = DexClass(
            'Lcom/example/Model;',
            'Lcom/example/BaseModel;',
            [],
            1,
            fields=[DexField('INSTANCE', 'Lcom/example/Model;', 0x8)],
        )
        ctx = self._context({
            'com.example.BaseCallback': base_callback,
            'com.example.SubCallback': sub_callback,
            'com.example.BaseModel': super_owner,
            'com.example.Model': owner,
        })
        points = {
            'LISTEN_NOW_MODEL': [{
                'className': 'com.example.Model',
                'requiredFields': [
                    {'typeName': 'com.example.BaseCallback', 'includeStatic': False},
                    {'typeName': 'com.example.Marker', 'includeStatic': False, 'fieldName': 'cb'},
                    {'typeName': 'com.example.Model', 'includeStatic': True, 'fieldName': 'INSTANCE'},
                ],
            }],
        }
        checks, errors = verify_required_fields(ctx, points)
        self.assertEqual(3, checks)
        self.assertEqual([], errors)

    def test_required_fields_reject_missing_type_mismatch_static_and_name_mismatch(self):
        owner = DexClass(
            'Lxvk;',
            'Ljava/lang/Object;',
            [],
            1,
            fields=[
                DexField('l', 'Lcom/apple/android/music/listennow/ListenNowEpoxyController$r0;', 1),
                DexField('s', 'Lcom/example/StaticOnly;', 0x8),
            ],
        )
        r0 = DexClass('Lcom/apple/android/music/listennow/ListenNowEpoxyController$r0;', 'Ljava/lang/Object;', [], 1)
        static_only = DexClass('Lcom/example/StaticOnly;', 'Ljava/lang/Object;', [], 1)
        ctx = self._context({
            'xvk': owner,
            'com.apple.android.music.listennow.ListenNowEpoxyController$r0': r0,
            'com.example.StaticOnly': static_only,
        })

        cases = [
            ('missing_field', {'typeName': 'com.apple.android.music.listennow.ListenNowEpoxyController$R', 'includeStatic': False}),
            ('type_mismatch', {'typeName': 'java.lang.String', 'includeStatic': False, 'fieldName': 'l'}),
            ('static_rejected', {'typeName': 'com.example.StaticOnly', 'includeStatic': False}),
            ('name_mismatch', {'typeName': 'com.apple.android.music.listennow.ListenNowEpoxyController$r0', 'includeStatic': False, 'fieldName': 'other'}),
        ]
        for label, req in cases:
            with self.subTest(label=label):
                checks, errors = verify_required_fields(ctx, {
                    'LISTEN_NOW_MODEL': [{'className': 'xvk', 'requiredFields': [req]}],
                })
                self.assertEqual(1, checks)
                self.assertEqual(1, len(errors))
                self.assertIn('LISTEN_NOW_MODEL', errors[0])
                self.assertIn('xvk', errors[0])
                self.assertIn(req['typeName'], errors[0])


class PlaylistAndCuratorMemberTest(unittest.TestCase):
    @staticmethod
    def _context(classes):
        class Context:
            def find_class(self, name):
                return classes.get(name)
        return Context()

    @staticmethod
    def _method_checker(ctx, errors):
        def method(owner, name, params=None, returns=None, static=None):
            t = dict(className=owner, methodName=name, parameterTypeNames=params,
                     returnTypeName=returns, isStatic=static)
            found = matching_methods(ctx, t) if owner else []
            if len(found) != 1:
                errors.append(f'{owner}#{name}: expected one matching member, got {len(found)}')
                return None
            return found[0]
        return method

    def test_playlist_catalog_id_method_passes_and_rejects_tampered_name(self):
        media_entity = DexClass(
            'Lcom/apple/android/music/mediaapi/models/MediaEntity;',
            'Ljava/lang/Object;',
            [],
            1,
            methods=[DexMethod('catalogId', '', 'Ljava/lang/String;', [], 1)],
        )
        playlist = DexClass(
            'Lcom/apple/android/music/mediaapi/models/Playlist;',
            'Lcom/apple/android/music/mediaapi/models/MediaEntity;',
            [],
            1,
        )
        ctx = self._context({
            'com.apple.android.music.mediaapi.models.MediaEntity': media_entity,
            'com.apple.android.music.mediaapi.models.Playlist': playlist,
        })
        points = {
            'PLAYLIST_ENTITY_CLASS': [{
                'className': 'com.apple.android.music.mediaapi.models.Playlist',
                'runtimeMemberNames': {'PLAYLIST_CATALOG_ID_METHOD': 'catalogId'},
            }],
        }
        errors = []
        verify_playlist_entity_members(points, self._method_checker(ctx, errors))
        self.assertEqual([], errors)

        tampered = copy.deepcopy(points)
        tampered['PLAYLIST_ENTITY_CLASS'][0]['runtimeMemberNames']['PLAYLIST_CATALOG_ID_METHOD'] = 'wrongId'
        tampered_errors = []
        verify_playlist_entity_members(tampered, self._method_checker(ctx, tampered_errors))
        self.assertEqual(1, len(tampered_errors))
        self.assertIn('Playlist#wrongId', tampered_errors[0])

    def test_catalog_attributes_curator_name_passes_and_rejects_tampered_name(self):
        attributes = DexClass(
            'Lcom/apple/android/music/mediaapi/models/internals/Attributes;',
            'Ljava/lang/Object;',
            [],
            1,
            methods=[
                DexMethod('getName', '', 'Ljava/lang/String;', [], 1),
                DexMethod('getArtistName', '', 'Ljava/lang/String;', [], 1),
                DexMethod('getAlbumName', '', 'Ljava/lang/String;', [], 1),
                DexMethod('getCuratorName', '', 'Ljava/lang/String;', [], 1),
                DexMethod('getIsrc', '', 'Ljava/lang/String;', [], 1),
                DexMethod('getGenreName', '', 'Ljava/lang/String;', [], 1),
                DexMethod('getGenreNames', '', '[Ljava/lang/String;', [], 1),
            ],
        )
        ctx = self._context({
            'com.apple.android.music.mediaapi.models.internals.Attributes': attributes,
        })
        catalog = {
            'CATALOG_ATTRIBUTES_NAME_METHOD': 'getName',
            'CATALOG_ATTRIBUTES_ARTIST_NAME_METHOD': 'getArtistName',
            'CATALOG_ATTRIBUTES_ALBUM_NAME_METHOD': 'getAlbumName',
            'CATALOG_ATTRIBUTES_CURATOR_NAME_METHOD': 'getCuratorName',
            'CATALOG_ATTRIBUTES_ISRC_METHOD': 'getIsrc',
            'CATALOG_ATTRIBUTES_GENRE_NAME_METHOD': 'getGenreName',
            'CATALOG_ATTRIBUTES_GENRE_NAMES_METHOD': 'getGenreNames',
        }
        errors = []
        verify_catalog_attributes_members(
            catalog,
            'com.apple.android.music.mediaapi.models.internals.Attributes',
            self._method_checker(ctx, errors),
        )
        self.assertEqual([], errors)

        tampered = dict(catalog, CATALOG_ATTRIBUTES_CURATOR_NAME_METHOD='getWrongCurator')
        tampered_errors = []
        verify_catalog_attributes_members(
            tampered,
            'com.apple.android.music.mediaapi.models.internals.Attributes',
            self._method_checker(ctx, tampered_errors),
        )
        self.assertEqual(1, len(tampered_errors))
        self.assertIn('Attributes#getWrongCurator', tampered_errors[0])


@unittest.skipUnless(os.getenv('HLE_APPLE_MUSIC_1629_APK') and os.getenv('HLE_APPLE_PROFILE_1629_EXPORT'),
                     'requires original 1629 APK and current Kotlin profile export')
class Actual1629ApkMutationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ctx = ApkDexContext(os.environ['HLE_APPLE_MUSIC_1629_APK'])
        with open(os.environ['HLE_APPLE_PROFILE_1629_EXPORT']) as stream:
            cls.profile = json.load(stream)

    def test_current_1629_profile(self):
        result = verify_profile(self.ctx, self.profile)
        self.assertEqual([], result['errors'])
        self.assertGreater(result['semanticChecks'], 0)

    def test_1629_structural_guards_reject_legacy_members(self):
        custom = copy.deepcopy(self.profile)
        custom['hookPoints']['APPLE_CUSTOM_TEXT_VIEW'][0]['runtimeMemberNames'][
            'CUSTOM_TEXT_VIEW_FUTURE_RESOLVE_METHOD'] = 'g'
        self.assertTrue(any('inlined' in e for e in verify_profile(self.ctx, custom)['errors']))

        session = copy.deepcopy(self.profile)
        session['hookPoints']['RADIO_SEARCH_SESSION'][0]['runtimeMemberNames'][
            'RADIO_SEARCH_SESSION_KIND_CLASS'] = 'com.apple.android.music.mediaapi.repository.MediaApiRepository$SearchSessionType'
        self.assertTrue(any('SearchSessionType' in e for e in verify_profile(self.ctx, session)['errors']))

        routes = copy.deepcopy(self.profile)
        routes['hookPoints']['MEDIA_API_CATALOG_REQUEST_EXECUTOR'][2]['methodName'] = 'a'
        self.assertTrue(any('wrong catalogue route' in e for e in verify_profile(self.ctx, routes)['errors']))

        batch = copy.deepcopy(self.profile)
        batch['hookPoints']['MEDIA_API_CATALOG_REQUEST_EXECUTOR'][1]['parameterTypeNames'][4] = 'java.util.LinkedHashMap'
        self.assertTrue(any('idsMap(java.util.Map)' in e for e in verify_profile(self.ctx, batch)['errors']))


@unittest.skipUnless(os.getenv('HLE_APPLE_MUSIC_1631_APK') and os.getenv('HLE_APPLE_PROFILE_1631_EXPORT'),
                     'requires original 1631 APK and current Kotlin profile export')
class Actual1631ApkMutationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ctx = ApkDexContext(os.environ['HLE_APPLE_MUSIC_1631_APK'])
        with open(os.environ['HLE_APPLE_PROFILE_1631_EXPORT']) as stream:
            cls.profile = json.load(stream)

    def test_current_1631_profile(self):
        result = verify_profile(self.ctx, self.profile)
        self.assertEqual([], result['errors'])
        self.assertGreater(result['contractChecks'], 0)
        self.assertGreater(result['semanticChecks'], 0)

    def test_1631_structural_guards_reject_legacy_members(self):
        custom = copy.deepcopy(self.profile)
        custom['hookPoints']['APPLE_CUSTOM_TEXT_VIEW'][0]['runtimeMemberNames'][
            'CUSTOM_TEXT_VIEW_FUTURE_RESOLVE_METHOD'] = 'g'
        self.assertTrue(any('inlined' in e for e in verify_profile(self.ctx, custom)['errors']))

        session = copy.deepcopy(self.profile)
        session['hookPoints']['RADIO_SEARCH_SESSION'][0]['runtimeMemberNames'][
            'RADIO_SEARCH_SESSION_KIND_CLASS'] = 'com.apple.android.music.mediaapi.repository.MediaApiRepository$SearchSessionType'
        self.assertTrue(any('SearchSessionType' in e for e in verify_profile(self.ctx, session)['errors']))

        routes = copy.deepcopy(self.profile)
        routes['hookPoints']['MEDIA_API_CATALOG_REQUEST_EXECUTOR'][2]['methodName'] = 'a'
        self.assertTrue(any('wrong catalogue route' in e for e in verify_profile(self.ctx, routes)['errors']))

        batch = copy.deepcopy(self.profile)
        batch['hookPoints']['MEDIA_API_CATALOG_REQUEST_EXECUTOR'][1]['parameterTypeNames'][4] = 'java.util.LinkedHashMap'
        self.assertTrue(any('idsMap(java.util.Map)' in e for e in verify_profile(self.ctx, batch)['errors']))

        sheet = copy.deepcopy(self.profile)
        sheet['hookPoints']['IN_APP_ACTION_SHEET_BINDING'][0]['className'] = 'fc7'
        self.assertTrue(any('action sheet binding' in e for e in verify_profile(self.ctx, sheet)['errors']))

        listen_now = copy.deepcopy(self.profile)
        listen_now['hookPoints']['LISTEN_NOW_MODEL'][0]['runtimeMemberNames']['LISTEN_NOW_MODEL_TITLE_FIELD'] = 'L'
        self.assertTrue(any('xvk.L' in e for e in verify_profile(self.ctx, listen_now)['errors']))

        extra = copy.deepcopy(self.profile)
        extra['hookPoints']['LISTEN_NOW_EXTRA_MODELS'][0]['runtimeMemberNames']['LISTEN_NOW_MODEL_TITLE_FIELD'] = 'L'
        self.assertTrue(any('kgg.L' in e for e in verify_profile(self.ctx, extra)['errors']))

        header = copy.deepcopy(self.profile)
        header['hookPoints']['LISTEN_NOW_SECTION_HEADER_MODEL'][0]['runtimeMemberNames']['LISTEN_NOW_HEADER_TITLE_FIELD'] = 'x'
        self.assertTrue(any('jne.x' in e for e in verify_profile(self.ctx, header)['errors']))

        playlist = copy.deepcopy(self.profile)
        playlist['hookPoints']['PLAYLIST_ENTITY_CLASS'][0]['runtimeMemberNames']['PLAYLIST_CATALOG_ID_METHOD'] = 'wrongId'
        self.assertTrue(any('Playlist#wrongId' in e for e in verify_profile(self.ctx, playlist)['errors']))

        curator = copy.deepcopy(self.profile)
        curator['hookPoints']['MEDIA_API_REPOSITORY_HOLDER_CLASS'][0]['runtimeMemberNames'][
            'CATALOG_ATTRIBUTES_CURATOR_NAME_METHOD'] = 'wrongCurator'
        self.assertTrue(any('Attributes#wrongCurator' in e for e in verify_profile(self.ctx, curator)['errors']))

    def test_1631_stale_listen_now_contract_is_rejected_and_exits_nonzero(self):
        stale = copy.deepcopy(self.profile)
        req_fields = stale['hookPoints']['LISTEN_NOW_MODEL'][0]['requiredFields']
        self.assertTrue(any(
            f['typeName'] == 'com.apple.android.music.listennow.ListenNowEpoxyController$r0'
            for f in req_fields
        ))
        req_fields[0]['typeName'] = 'com.apple.android.music.listennow.ListenNowEpoxyController$R'
        errors = verify_profile(self.ctx, stale)['errors']
        self.assertTrue(any('ListenNowEpoxyController$R' in e for e in errors), errors)

        with tempfile.NamedTemporaryFile('w', suffix='.json', delete=False) as tmp:
            json.dump(stale, tmp)
            tmp_path = tmp.name
        try:
            proc = subprocess.run(
                [
                    sys.executable,
                    str(Path(__file__).with_name('verify_apple_music_profile_export.py')),
                    '--apk',
                    os.environ['HLE_APPLE_MUSIC_1631_APK'],
                    '--profiles-json',
                    tmp_path,
                    '--profile-id',
                    'am-7.1.0-beta-1631',
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(0, proc.returncode)
            self.assertIn('ListenNowEpoxyController$R', proc.stdout + proc.stderr)
        finally:
            os.unlink(tmp_path)


@unittest.skipUnless(os.getenv('HLE_APPLE_MUSIC_1635_APK') and os.getenv('HLE_APPLE_PROFILE_1635_EXPORT'),
                     'requires original 1635 APK and current Kotlin profile export')
class Actual1635ApkMutationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ctx = ApkDexContext(os.environ['HLE_APPLE_MUSIC_1635_APK'])
        with open(os.environ['HLE_APPLE_PROFILE_1635_EXPORT']) as stream:
            cls.profile = json.load(stream)

    def test_current_1635_profile(self):
        result = verify_profile(self.ctx, self.profile)
        self.assertEqual([], result['errors'])
        self.assertGreater(result['contractChecks'], 0)
        self.assertGreater(result['semanticChecks'], 0)

    def test_1635_structural_guards_reject_legacy_members(self):
        custom = copy.deepcopy(self.profile)
        custom['hookPoints']['APPLE_CUSTOM_TEXT_VIEW'][0]['runtimeMemberNames'][
            'CUSTOM_TEXT_VIEW_FUTURE_RESOLVE_METHOD'] = 'g'
        self.assertTrue(any('inlined' in e for e in verify_profile(self.ctx, custom)['errors']))

        session = copy.deepcopy(self.profile)
        session['hookPoints']['RADIO_SEARCH_SESSION'][0]['runtimeMemberNames'][
            'RADIO_SEARCH_SESSION_KIND_CLASS'] = 'com.apple.android.music.mediaapi.repository.MediaApiRepository$SearchSessionType'
        self.assertTrue(any('SearchSessionType' in e for e in verify_profile(self.ctx, session)['errors']))

        routes = copy.deepcopy(self.profile)
        routes['hookPoints']['MEDIA_API_CATALOG_REQUEST_EXECUTOR'][2]['methodName'] = 'a'
        self.assertTrue(any('wrong catalogue route' in e for e in verify_profile(self.ctx, routes)['errors']))

        batch = copy.deepcopy(self.profile)
        batch['hookPoints']['MEDIA_API_CATALOG_REQUEST_EXECUTOR'][1]['parameterTypeNames'][4] = 'java.util.LinkedHashMap'
        self.assertTrue(any('idsMap(java.util.Map)' in e for e in verify_profile(self.ctx, batch)['errors']))

        sheet = copy.deepcopy(self.profile)
        sheet['hookPoints']['IN_APP_ACTION_SHEET_BINDING'][0]['className'] = 't1a'
        self.assertTrue(any('action sheet binding' in e for e in verify_profile(self.ctx, sheet)['errors']))

        listen_now = copy.deepcopy(self.profile)
        listen_now['hookPoints']['LISTEN_NOW_MODEL'][0]['runtimeMemberNames']['LISTEN_NOW_MODEL_TITLE_FIELD'] = 'M'
        self.assertTrue(any('zwk.M' in e for e in verify_profile(self.ctx, listen_now)['errors']))

        extra = copy.deepcopy(self.profile)
        extra['hookPoints']['LISTEN_NOW_EXTRA_MODELS'][0]['runtimeMemberNames']['LISTEN_NOW_MODEL_TITLE_FIELD'] = 'U'
        self.assertTrue(any('pfg.U' in e for e in verify_profile(self.ctx, extra)['errors']))

        header = copy.deepcopy(self.profile)
        header['hookPoints']['LISTEN_NOW_SECTION_HEADER_MODEL'][0]['runtimeMemberNames']['LISTEN_NOW_HEADER_TITLE_FIELD'] = 'x'
        self.assertTrue(any('pme.x' in e for e in verify_profile(self.ctx, header)['errors']))

        playlist = copy.deepcopy(self.profile)
        playlist['hookPoints']['PLAYLIST_ENTITY_CLASS'][0]['runtimeMemberNames']['PLAYLIST_CATALOG_ID_METHOD'] = 'wrongId'
        self.assertTrue(any('Playlist#wrongId' in e for e in verify_profile(self.ctx, playlist)['errors']))

        curator = copy.deepcopy(self.profile)
        curator['hookPoints']['MEDIA_API_REPOSITORY_HOLDER_CLASS'][0]['runtimeMemberNames'][
            'CATALOG_ATTRIBUTES_CURATOR_NAME_METHOD'] = 'wrongCurator'
        self.assertTrue(any('Attributes#wrongCurator' in e for e in verify_profile(self.ctx, curator)['errors']))

    def test_1635_stale_listen_now_contract_is_rejected_and_exits_nonzero(self):
        stale = copy.deepcopy(self.profile)
        req_fields = stale['hookPoints']['LISTEN_NOW_MODEL'][0]['requiredFields']
        self.assertTrue(any(
            f['typeName'] == 'com.apple.android.music.listennow.ListenNowEpoxyController$r0'
            for f in req_fields
        ))
        req_fields[0]['typeName'] = 'com.apple.android.music.listennow.ListenNowEpoxyController$R'
        errors = verify_profile(self.ctx, stale)['errors']
        self.assertTrue(any('ListenNowEpoxyController$R' in e for e in errors), errors)

        with tempfile.NamedTemporaryFile('w', suffix='.json', delete=False) as tmp:
            json.dump(stale, tmp)
            tmp_path = tmp.name
        try:
            proc = subprocess.run(
                [
                    sys.executable,
                    str(Path(__file__).with_name('verify_apple_music_profile_export.py')),
                    '--apk',
                    os.environ['HLE_APPLE_MUSIC_1635_APK'],
                    '--profiles-json',
                    tmp_path,
                    '--profile-id',
                    'am-7.1.0-1635',
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(0, proc.returncode)
            self.assertIn('ListenNowEpoxyController$R', proc.stdout + proc.stderr)
        finally:
            os.unlink(tmp_path)


@unittest.skipUnless(os.getenv('HLE_APPLE_MUSIC_APK') and os.getenv('HLE_APPLE_PROFILE_EXPORT'),
                     'requires original APK and current Kotlin profile export')
class ActualApkMutationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ctx = ApkDexContext(os.environ['HLE_APPLE_MUSIC_APK'])
        with open(os.environ['HLE_APPLE_PROFILE_EXPORT']) as stream:
            cls.profile = json.load(stream)
        if isinstance(cls.profile, list):
            cls.profile = next(p for p in cls.profile if p['id'] == 'am-6.5.3-1599')

    def test_current_profile(self):
        self.assertEqual([], verify_profile(self.ctx, self.profile)['errors'])

    def test_partial_network_retry_chain_is_rejected(self):
        profile = copy.deepcopy(self.profile)
        names = profile['hookPoints']['EXO_MEDIA_PLAYER'][0]['runtimeMemberNames']
        for member in list(names):
            if member.startswith(('EXO_SHOULD_SKIP_', 'EXO_PLAYER_', 'EXO_EVENT_HANDLER_')):
                del names[member]
        names['EXO_PLAYER_RETRY_METHOD'] = 'retry'
        self.assertTrue(any('incomplete network retry member chain' in error
                            for error in verify_profile(self.ctx, profile)['errors']))

    def test_stale_and_repurposed_members_are_rejected(self):
        mutations = [
            ('IN_APP_QUEUE_ADAPTER_SUBMIT', None, 'Y8.a'),
            ('APPLE_PLAYER_UTIL_CLASS', None, 'com.apple.android.music.player.O'),
            ('LISTEN_NOW_MODEL', None, 'com.apple.android.music.l1'),
            ('LYRICS_UI_ON_CREATE_VIEW', 'LYRICS_UI_BINDING_FIELD', 'i0'),
            ('LYRICS_UI_ON_CREATE_VIEW', 'LYRICS_UI_VIEW_MODEL_FIELD', 'j1'),
            ('LYRICS_UI_ON_CREATE_VIEW', 'LYRICS_UI_ADAPTER_FIELD', 'k0'),
            ('MEDIA_API_REPOSITORY_HOLDER_CLASS', 'MEDIA_API_DIRECT_QUERY_METHOD', 'B'),
            ('IN_APP_HISTORY_UPDATE', 'QUEUE_HISTORY_ENTRY_CLASS_NAME', 'Z8.d'),
        ]
        for point, member, value in mutations:
            with self.subTest(point=point, member=member):
                profile = copy.deepcopy(self.profile)
                target = profile['hookPoints'][point][0]
                if member:
                    target['runtimeMemberNames'][member] = value
                else:
                    target['className'] = value
                self.assertTrue(verify_profile(self.ctx, profile)['errors'])


@unittest.skipUnless(os.getenv('HLE_APPLE_MUSIC_1607_APK') and os.getenv('HLE_APPLE_PROFILE_1607_EXPORT'),
                     'requires original 1607 APK and current Kotlin profile export')
class Actual1607ApkMutationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ctx = ApkDexContext(os.environ['HLE_APPLE_MUSIC_1607_APK'])
        with open(os.environ['HLE_APPLE_PROFILE_1607_EXPORT']) as stream:
            cls.profile = json.load(stream)

    def test_current_1607_profile(self):
        result = verify_profile(self.ctx, self.profile)
        self.assertEqual([], result['errors'])
        self.assertGreater(result['semanticChecks'], 0)

    def test_same_signature_search_station_executor_is_not_catalogue_search(self):
        profile = copy.deepcopy(self.profile)
        search = profile['hookPoints']['MEDIA_API_CATALOG_REQUEST_EXECUTOR'][2]
        search['methodName'] = 'e'
        self.assertEqual(1, len(matching_methods(self.ctx, search)))
        self.assertTrue(any('wrong catalogue route' in e for e in verify_profile(self.ctx, profile)['errors']))

    def test_indirect_consumers_cannot_pass_with_wrong_member_owners_or_signatures(self):
        # These cases used to pass the outer-target verifier. The contracts must
        # follow the actual consumer, not find a matching letter on its Hook owner.
        mutations = [
            ('LYRICS_COOKIE_JAR', 'LYRICS_COOKIE_VALUE_FIELD', 'c', 'kk.l.c'),
            ('IN_APP_QUEUE_ADAPTER_SUBMIT', 'QUEUE_ITEM_METADATA_FIELD', 'b', 'z3.v.b'),
            ('IN_APP_QUEUE_ADAPTER_SUBMIT', 'QUEUE_ITEM_ID_FIELD', 'd', 'z3.v.d'),
            ('COMPOSE_OBSERVE_AS_STATE', 'LIBRARY_COMPOSE_STATE_POLICY_FIELD', 'c', 'z0.y0.c'),
            ('COMPOSE_OBSERVE_AS_STATE', 'LIBRARY_COMPOSE_STATE_SET_VALUE_METHOD', 'getValue', 'z0.y0#getValue'),
            ('LYRICS_GRADIENT_MASK_UPDATE', 'LYRICS_GRADIENT_MASK_POSITIONS_FIELD', 'g', 'Layout$a.g'),
            ('EPOXY_FINAL_BIND', 'EPOXY_FINAL_HOLDER_MODEL_HOLDER_METHOD', 'missing', 'com.airbnb.epoxy.J#missing'),
            ('LOCAL_MEDIA_PLAYER_CONTROLLER_STATE', 'PLAYBACK_MEDIA_ITEM_DURATION_METHOD', 'getTitle', 'PlayerMediaItem#getTitle'),
            ('LYRICS_VIEW_MODEL_LOAD', 'LYRICS_NATIVE_VECTOR_SIZE_METHOD', 'get', 'Vector$StringVectorNative#get'),
            ('LYRICS_VIEW_MODEL_LOAD', 'LYRICS_NATIVE_SET_TRANSLATION_METHOD', 'getTranslationLanguages', 'SongInfoNative#getTranslationLanguages'),
            ('LYRICS_UI_ON_CREATE_VIEW', 'LYRICS_VIEW_MODEL_TRANSLATION_AVAILABLE_GETTER', 'getTranslationSelectedLiveResult', 'PlayerLyricsViewModel#getTranslationSelectedLiveResult'),
            ('MEDIA_API_REPOSITORY_HOLDER_CLASS', 'CATALOG_ATTRIBUTES_PLAY_PARAMS_METHOD', 'getName', 'Attributes#getName'),
        ]
        for point, member, value, expected in mutations:
            with self.subTest(point=point, member=member):
                profile = copy.deepcopy(self.profile)
                profile['hookPoints'][point][0]['runtimeMemberNames'][member] = value
                errors = verify_profile(self.ctx, profile)['errors']
                self.assertTrue(any(expected in error for error in errors), errors)

    def test_previous_beta_identifiers_cannot_pass_as_verified_1607_targets(self):
        mutations = [
            ('APP_COMPAT_THEME_STATE', 'k.f'),
            ('LYRICS_SOURCE_MENU_CLICK_LISTENER', 'com.apple.android.music.player.fragment.b0'),
            ('LYRICS_WORD_RENDER_ADAPTER', 'com.apple.android.music.player.A'),
            ('APPLE_PLAYER_UTIL_CLASS', 'com.apple.android.music.player.P'),
            ('APPLE_TEXT_STYLE_UTILS', 'com.apple.android.music.utils.g1'),
            ('LYRICS_NETWORK_REQUEST', 'x9.Q0'),
            ('COMPOSE_NEVER_EQUAL_POLICY', 'z0.t0'),
        ]
        for point, owner in mutations:
            with self.subTest(point=point):
                profile = copy.deepcopy(self.profile)
                profile['hookPoints'][point][0]['className'] = owner
                self.assertTrue(verify_profile(self.ctx, profile)['errors'])


@unittest.skipUnless(os.getenv('HLE_APPLE_MUSIC_1609_APK') and os.getenv('HLE_APPLE_PROFILE_1609_EXPORT'),
                     'requires original 1609 APK and current Kotlin profile export')
class Actual1609ApkMutationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.ctx = ApkDexContext(os.environ['HLE_APPLE_MUSIC_1609_APK'])
        with open(os.environ['HLE_APPLE_PROFILE_1609_EXPORT']) as stream:
            cls.profile = json.load(stream)

    def test_current_profile(self):
        self.assertEqual([], verify_profile(self.ctx, self.profile)['errors'])

    def test_same_signature_different_roles_are_rejected(self):
        mutations = [
            ('MEDIA_API_CATALOG_REQUEST_EXECUTOR', 2, 'methodName', 'i', 'wrong catalogue route'),
            ('IN_APP_ACTION_SHEET_BINDING', 0, 'className', 'q8.t7', 'CollectionItemView'),
        ]
        for point, index, member, value, expected in mutations:
            with self.subTest(point=point):
                profile = copy.deepcopy(self.profile)
                target = profile['hookPoints'][point][index]
                target[member] = value
                self.assertEqual(1, len(matching_methods(self.ctx, target)))
                errors = verify_profile(self.ctx, profile)['errors']
                self.assertTrue(any(expected in error for error in errors), errors)

    def test_unrelated_boolean_preference_getters_are_rejected(self):
        for getter in ['a', 'd']:
            with self.subTest(getter=getter):
                profile = copy.deepcopy(self.profile)
                profile['hookPoints']['APPLE_SHARED_PREFERENCES_CLASS'][0]['runtimeMemberNames'][
                    'LYRICS_PREFERENCES_TRANSLATION_GETTER'] = getter
                errors = verify_profile(self.ctx, profile)['errors']
                self.assertTrue(any('translation getter reads the wrong' in e for e in errors), errors)


if __name__ == '__main__':
    unittest.main()
