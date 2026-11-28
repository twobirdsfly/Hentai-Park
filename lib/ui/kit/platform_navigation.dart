import 'package:flutter/material.dart';

import '../../core/platform_capabilities.dart';
import '../../engine/platform_bridge.dart';
import '../theme.dart';
import 'tokens.dart';

/// 导航先遵循设备平台，再根据窗口空间调整密度。
class PlatformNavigation extends StatelessWidget {
  const PlatformNavigation({
    super.key,
    required this.destinations,
    required this.selectedIndex,
    required this.onSelected,
    required this.wide,
  });

  final List<NavigationDestination> destinations;
  final int selectedIndex;
  final ValueChanged<int> onSelected;
  final bool wide;

  static bool expandedSidebar(BuildContext context) {
    final size = MediaQuery.sizeOf(context);
    return size.width >= 840 &&
        (PlatformCapabilities.desktop || size.shortestSide >= 600);
  }

  static bool usesSidebar(BuildContext context) =>
      PlatformCapabilities.desktop || expandedSidebar(context);

  @override
  Widget build(BuildContext context) {
    if (PlatformCapabilities.desktop) {
      return SizedBox(
        width: wide ? 224 : 56,
        child: ListView(
          padding: const EdgeInsets.symmetric(vertical: Gap.l),
          children: [
            for (var i = 0; i < destinations.length; i++)
              Tooltip(
                message: destinations[i].tooltip ?? destinations[i].label,
                child: Semantics(
                  selected: i == selectedIndex,
                  child: Padding(
                    padding: const EdgeInsets.symmetric(
                      horizontal: Gap.xs,
                      vertical: Gap.xs,
                    ),
                    child: Material(
                      color: i == selectedIndex
                          ? context.colors.secondaryContainer
                          : Colors.transparent,
                      shape: const RoundedRectangleBorder(
                        borderRadius: Radii.tiny,
                      ),
                      clipBehavior: Clip.antiAlias,
                      child: InkWell(
                        borderRadius: Radii.tiny,
                        onTap: () => onSelected(i),
                        child: ConstrainedBox(
                          constraints: const BoxConstraints(minHeight: 40),
                          child: Padding(
                            padding: EdgeInsets.symmetric(
                              horizontal: wide ? Gap.l : Gap.s,
                            ),
                            child: Row(
                              mainAxisAlignment: wide
                                  ? MainAxisAlignment.start
                                  : MainAxisAlignment.center,
                              children: [
                                IconTheme.merge(
                                  data: IconThemeData(
                                    color: i == selectedIndex
                                        ? context.colors.onSecondaryContainer
                                        : context.colors.onSurfaceVariant,
                                  ),
                                  child: i == selectedIndex
                                      ? destinations[i].selectedIcon ??
                                            destinations[i].icon
                                      : destinations[i].icon,
                                ),
                                if (wide) ...[
                                  const SizedBox(width: Gap.m),
                                  Expanded(
                                    child: SelectionContainer.disabled(
                                      child: Text(destinations[i].label),
                                    ),
                                  ),
                                ],
                              ],
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ),
          ],
        ),
      );
    }
    if (wide) {
      return NavigationRail(
        scrollable: true,
        selectedIndex: selectedIndex,
        onDestinationSelected: onSelected,
        labelType: NavigationRailLabelType.all,
        groupAlignment: -.9,
        destinations: [
          for (final destination in destinations)
            NavigationRailDestination(
              icon: destination.icon,
              selectedIcon: destination.selectedIcon,
              label: SelectionContainer.disabled(
                child: Text(destination.label),
              ),
            ),
        ],
      );
    }
    return NavigationBar(
      selectedIndex: selectedIndex,
      onDestinationSelected: onSelected,
      labelBehavior: NavigationDestinationLabelBehavior.alwaysShow,
      destinations: destinations,
    );
  }
}

/// 同一正文槽跨越底栏、宽屏侧栏与 UIKit 竖栏，保留已访问页面的状态。
class AdaptiveNavigationScaffold extends StatelessWidget {
  const AdaptiveNavigationScaffold({
    super.key,
    required this.destinations,
    required this.selectedIndex,
    required this.onSelected,
    required this.body,
  });
  final List<NavigationDestination> destinations;
  final int selectedIndex;
  final ValueChanged<int> onSelected;
  final Widget body;

  @override
  Widget build(BuildContext context) =>
      ValueListenableBuilder<SystemBarRegion?>(
        valueListenable: PlatformBridge.barRegion,
        child: body,
        builder: (context, reported, child) {
          final ios = Theme.of(context).platform == TargetPlatform.iOS;
          final size = MediaQuery.sizeOf(context);
          final region =
              ios &&
                  reported?.window == size &&
                  MediaQuery.viewInsetsOf(context).bottom == 0
              ? reported
              : null;
          final sidebar =
              region == null && PlatformNavigation.usesSidebar(context);
          final navigation = PlatformNavigation(
            destinations: destinations,
            selectedIndex: selectedIndex,
            onSelected: onSelected,
            wide: PlatformNavigation.expandedSidebar(context),
          );
          final rect = region?.bounds;
          final safe = MediaQuery.paddingOf(context);
          final left = region?.left == true;
          final reserved = rect == null
              ? 0.0
              : left
              ? rect.right
              : size.width - rect.left;
          final inset = EdgeInsets.only(
            left: ios
                ? (left ? reserved.clamp(safe.left, size.width) : safe.left)
                : 0,
            right: ios
                ? (region != null && !left
                      ? reserved.clamp(safe.right, size.width)
                      : safe.right)
                : 0,
          );
          return Scaffold(
            bottomNavigationBar: region == null && !sidebar ? navigation : null,
            body: Stack(
              children: [
                Positioned.fill(
                  child: Padding(
                    padding: inset,
                    child: MediaQuery.removePadding(
                      context: context,
                      removeLeft: ios,
                      removeRight: ios,
                      child: Row(
                        children: [
                          if (sidebar) ...[
                            SafeArea(right: false, child: navigation),
                            const VerticalDivider(width: 1, thickness: .8),
                          ],
                          Expanded(key: const ValueKey('pages'), child: child!),
                        ],
                      ),
                    ),
                  ),
                ),
                if (rect != null)
                  Positioned.fromRect(
                    rect: rect,
                    child: Align(
                      alignment: Alignment.bottomCenter,
                      child: Material(
                        color: context.colors.surfaceContainerHigh,
                        shape: const StadiumBorder(),
                        clipBehavior: Clip.antiAlias,
                        child: SingleChildScrollView(
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              for (var i = 0; i < destinations.length; i++)
                                Semantics(
                                  selected: selectedIndex == i,
                                  child: IconButton(
                                    tooltip:
                                        destinations[i].tooltip ??
                                        destinations[i].label,
                                    onPressed: () => onSelected(i),
                                    isSelected: selectedIndex == i,
                                    selectedIcon: destinations[i].selectedIcon,
                                    icon: destinations[i].icon,
                                  ),
                                ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
              ],
            ),
          );
        },
      );
}
