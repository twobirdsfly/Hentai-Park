import 'dart:ui' show DisplayFeature, DisplayFeatureState, DisplayFeatureType;

import 'package:flutter/material.dart';

/// 单窗页面使用铰链分隔后面积较大的连续区域；普通折痕保持展开布局。
class FoldViewport extends StatelessWidget {
  const FoldViewport({super.key, required this.child});
  final Widget child;

  @override
  Widget build(BuildContext context) {
    final mq = MediaQuery.of(context);
    final full = Offset.zero & mq.size;
    var pane = full;
    if (Theme.of(context).platform == TargetPlatform.android) {
      final hinges = mq.displayFeatures.where(
        (feature) =>
            feature.type == DisplayFeatureType.hinge ||
            (feature.type == DisplayFeatureType.fold &&
                feature.state == DisplayFeatureState.postureHalfOpened),
      );
      var panes = [full];
      for (final feature in hinges) {
        final cut = feature.bounds;
        panes = [
          for (final pane in panes)
            if ((cut.left > pane.left &&
                    cut.right < pane.right &&
                    cut.top <= pane.top &&
                    cut.bottom >= pane.bottom) ||
                (cut.top > pane.top &&
                    cut.bottom < pane.bottom &&
                    cut.left <= pane.left &&
                    cut.right >= pane.right))
              ...DisplayFeatureSubScreen.subScreensInBounds(pane, [cut])
            else
              pane,
        ];
      }
      final rtl = Directionality.of(context) == TextDirection.rtl;
      var area = -1.0;
      for (final candidate in panes) {
        final next = candidate.width * candidate.height;
        if (next > area ||
            (next == area && rtl && candidate.left > pane.left)) {
          pane = candidate;
          area = next;
        }
      }
    }
    final insets = EdgeInsets.fromLTRB(
      pane.left,
      pane.top,
      full.right - pane.right,
      full.bottom - pane.bottom,
    );
    final data = mq.removeDisplayFeatures(pane);
    return Padding(
      padding: insets,
      child: MediaQuery(
        data: pane == full
            ? mq
            : data.copyWith(
                size: pane.size,
                displayFeatures: [
                  for (final feature in data.displayFeatures)
                    DisplayFeature(
                      bounds: feature.bounds.shift(-pane.topLeft),
                      type: feature.type,
                      state: feature.state,
                    ),
                ],
              ),
        child: child,
      ),
    );
  }
}
