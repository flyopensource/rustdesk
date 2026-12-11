import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../common.dart';
import '../../models/platform_model.dart';
import 'dialog.dart';

class AndroidDeviceStatusCard extends StatefulWidget {
  const AndroidDeviceStatusCard({super.key});

  @override
  State<AndroidDeviceStatusCard> createState() =>
      _AndroidDeviceStatusCardState();
}

class _AndroidDeviceStatusCardState extends State<AndroidDeviceStatusCard> {
  String _deviceId = '';
  ServerProfileStatus? _status;
  Timer? _refreshTimer;

  @override
  void initState() {
    super.initState();
    _refresh();
    _refreshTimer =
        Timer.periodic(const Duration(seconds: 2), (_) => _refresh());
  }

  Future<void> _refresh() async {
    final deviceId = await bind.mainGetMyId();
    final status = await getServerProfileStatus();
    if (!mounted) return;
    setState(() {
      _deviceId = deviceId;
      if (status != null) _status = status;
    });
  }

  Future<void> _showDetails() async {
    await gFFI.serverModel.refreshManagedStorage();
    await _refresh();
    if (!mounted || _status == null) return;
    showAndroidRemoteConfigurationStatus(gFFI.dialogManager, _status!,
        deviceId: _deviceId);
  }

  @override
  void dispose() {
    _refreshTimer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.only(top: 10, bottom: 4, left: 2, right: 2),
      child: Material(
        color: theme.cardColor,
        borderRadius: BorderRadius.circular(13),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: _showDetails,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('${translate('Your Device')} · ${translate('ID')}',
                    style: theme.textTheme.bodyMedium
                        ?.copyWith(color: theme.hintColor)),
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        _deviceId.isEmpty
                            ? translate('Generating ...')
                            : _deviceId,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.headlineSmall?.copyWith(
                          fontWeight: FontWeight.w600,
                          letterSpacing: 1,
                        ),
                      ),
                    ),
                    IconButton(
                      tooltip: translate('Copy to clipboard'),
                      visualDensity: VisualDensity.compact,
                      icon: const Icon(Icons.copy_outlined, size: 20),
                      onPressed: _deviceId.isEmpty
                          ? null
                          : () async {
                              await Clipboard.setData(
                                  ClipboardData(text: _deviceId));
                              showToast(translate('Copied'));
                            },
                    ),
                  ],
                ),
                AnimatedBuilder(
                  animation: gFFI.serverModel,
                  builder: (context, child) {
                    final state = androidRemoteConfigurationState(_status,
                        activeSessions: androidActiveSessionCount(),
                        statusNum: gFFI.serverModel.connectStatus);
                    final color = switch (state) {
                      AndroidRemoteConfigurationState.ready ||
                      AndroidRemoteConfigurationState.remoteControlInProgress =>
                        Colors.green,
                      AndroidRemoteConfigurationState.connectionIssue =>
                        Colors.red,
                      AndroidRemoteConfigurationState.partiallyReady =>
                        Colors.orange,
                      _ => theme.hintColor,
                    };
                    return Row(
                      children: [
                        Icon(Icons.circle, size: 8, color: color),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            _status == null
                                ? translate('Waiting')
                                : androidRemoteConfigurationStateLabel(state),
                            style: theme.textTheme.bodyMedium,
                          ),
                        ),
                        Icon(Icons.chevron_right,
                            size: 20, color: theme.hintColor),
                      ],
                    );
                  },
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
