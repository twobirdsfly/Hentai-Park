import 'dart:ui';

import '../../novel/novel_speech.dart';
import '../theme.dart';

final _han = RegExp(r'[㐀-鿿]');
final _kanaOrHangul = RegExp(r'[ぁ-ヿ가-힣]');

/// 优先使用当前正文或译文的语言；缺少声明时仅对中文界面下的汉字正文应用中文回退。
String? novelChineseScript(String language, Locale locale, String text) {
  final uiScript = ParkText.chineseScript(locale);
  final code = language.trim().toLowerCase().replaceAll('_', '-');
  if (code == 'zh' || code == '中文' || code == 'chinese') {
    return uiScript ?? 'SC';
  }
  if (code.startsWith('zh-')) {
    final tags = code.split('-');
    if (tags.contains('hans')) return 'SC';
    if (tags.contains('hant') || tags.any(const {'hk', 'tw', 'mo'}.contains)) {
      return 'TC';
    }
    return 'SC';
  }
  if (code.isNotEmpty) {
    return switch (NovelSpeech.normalizeLanguage(language)) {
      'zh-TW' => 'TC',
      'zh-CN' => 'SC',
      _ => null,
    };
  }
  return uiScript != null &&
          _han.hasMatch(text) &&
          !_kanaOrHangul.hasMatch(text)
      ? uiScript
      : null;
}
