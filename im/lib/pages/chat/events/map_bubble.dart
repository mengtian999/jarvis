// SPDX-FileCopyrightText: 2019-Present Christian Kußowski
// SPDX-FileCopyrightText: 2019-Present Contributors to FluffyChat
//
// SPDX-License-Identifier: AGPL-3.0-or-later

import 'package:flutter/material.dart';
import 'package:maplibre_gl/maplibre_gl.dart';

class MapBubble extends StatefulWidget {
  final double latitude;
  final double longitude;
  final double zoom;
  final double width;
  final double height;
  final double radius;
  final VoidCallback? onTap;

  const MapBubble({
    required this.latitude,
    required this.longitude,
    this.zoom = 14.0,
    this.width = 400,
    this.height = 400,
    this.radius = 10.0,
    this.onTap,
    super.key,
  });

  @override
  MapBubbleState createState() => MapBubbleState();
}

class MapBubbleState extends State<MapBubble> {
  MapLibreMapController? controller;

  static const _style = MapLibreStyles.openfreemapLiberty;

  Future<void> _onStyleLoaded() async {
    final controller = this.controller;
    if (controller == null) return;
    await controller.addSymbol(
      SymbolOptions(
        geometry: LatLng(widget.latitude, widget.longitude),
        iconImage: 'marker',
        iconSize: 1.2,
        iconAnchor: 'bottom',
      ),
    );
  }

  @override
  void dispose() {
    controller = null;
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Container(
      constraints: BoxConstraints.loose(Size(widget.width, widget.height)),
      child: AspectRatio(
        aspectRatio: widget.width / widget.height,
        child: MapLibreMap(
          styleString: _style,
          initialCameraPosition: CameraPosition(
            target: LatLng(widget.latitude, widget.longitude),
            zoom: widget.zoom,
          ),
          onMapCreated: (c) => controller = c,
          onStyleLoadedCallback: _onStyleLoaded,
          onMapClick: (_, _) => widget.onTap?.call(),
          compassEnabled: false,
          annotationConsumeTapEvents: const <AnnotationType>[],
        ),
      ),
    );
  }
}
