package com.example.hou

import android.content.Context
import android.graphics.Color as AndroidColor
import android.widget.Toast
import com.example.hou.BuildConfig
import com.example.hou.data.model.PoiItem
import com.example.hou.data.model.RouteFeature
import com.example.hou.data.model.RouteStep
import com.example.hou.data.network.RetrofitClient
import com.skt.tmap.overlay.TMapMarkerItem
import com.skt.tmap.TMapPoint
import com.skt.tmap.overlay.TMapPolyLine
import com.skt.tmap.TMapView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.*

/**
 * 침수 배너 표시 상태.
 * NONE      : 배너 없음
 * CAUTION   : 경로상 주의 구간 (위험도 50~69)
 * DANGER    : 경로상 위험 구간 (위험도 70 이상)
 */
enum class FloodBannerState { NONE, CAUTION, DANGER }

/**
 * POI 검색, 경로 탐색, 경로 렌더링을 담당합니다.
 * 침수 우회는 수행하지 않으며, 경로상 침수 위험도에 따라 배너 경고만 표시합니다.
 */
class RouteManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val tMapView: TMapView,
    private val getPinBitmap: (Int) -> android.graphics.Bitmap,
    private val onRouteReady: (summary: String) -> Unit,
    private val onRerouteComplete: () -> Unit,
    private val onSearchResults: (List<PoiItem>) -> Unit,
    private val onFloodBanner: ((FloodBannerState) -> Unit)? = null,
) {
    companion object {
        /** 경로 포인트 기준 침수 셀 감지 반경 (미터) */
        private const val ROUTE_FLOOD_CHECK_RADIUS_M = 60.0

        /** 주의 구간 최소 위험도 */
        private const val RISK_CAUTION = 50

        /** 위험 구간 최소 위험도 */
        private const val RISK_DANGER = 70
    }

    // ──────────────────────────────────────────
    // 공유 데이터
    // ──────────────────────────────────────────
    val allRoutePoints = mutableListOf<TMapPoint>()
    val routeSteps     = mutableListOf<RouteStep>()
    val upcomingSteps  = mutableListOf<RouteStep>()
    var destinationPoint: TMapPoint? = null
    var destinationName: String = ""

    var floodDataset: FloodDataset = FloodDataset(emptyList())

    // ──────────────────────────────────────────
    // POI 검색
    // ──────────────────────────────────────────
    fun searchPOI(query: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val resp = RetrofitClient.tmapService.searchPOI(
                    appKey  = BuildConfig.TMAP_APP_KEY,
                    keyword = query
                )
                withContext(Dispatchers.Main) {
                    val list = resp.body()?.searchPoiInfo?.pois?.poiList
                    if (resp.isSuccessful && !list.isNullOrEmpty()) {
                        onSearchResults(list)
                    } else {
                        onSearchResults(emptyList())
                        Toast.makeText(context, "검색 결과가 없습니다.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onSearchResults(emptyList())
                    Toast.makeText(context, "네트워크 오류가 발생했습니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ──────────────────────────────────────────
    // 목적지 설정 및 경로 탐색
    // ──────────────────────────────────────────
    fun setDestination(item: PoiItem, currentLocation: TMapPoint?) {
        val lat = item.noorLat.toDoubleOrNull() ?: return
        val lon = item.noorLon.toDoubleOrNull() ?: return
        destinationPoint = TMapPoint(lat, lon)
        destinationName = item.name

        tMapView.removeAllTMapPolyLine()
        tMapView.removeTMapMarkerItem("destination")

        val marker = TMapMarkerItem().apply {
            tMapPoint = destinationPoint
            name = item.name
            icon = getPinBitmap(R.drawable.ic_pin)
            setPosition(0.5f, 1.0f)
        }
        marker.id = "destination"
        tMapView.addTMapMarkerItem(marker)
        tMapView.setCenterPoint(lat, lon)
        tMapView.zoomLevel = 15

        currentLocation?.let { findRoute(it, destinationPoint!!) }
    }

    // ──────────────────────────────────────────
    // 경로 탐색 (일반 경로, 우회 없음)
    // ──────────────────────────────────────────
    fun findRoute(start: TMapPoint, end: TMapPoint, isRerouting: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            try {
                val resp = RetrofitClient.tmapService.getCarRoute(
                    appKey = BuildConfig.TMAP_APP_KEY,
                    body   = buildRouteBody(start, end)
                )
                withContext(Dispatchers.Main) {
                    if (resp.isSuccessful && resp.body() != null) {
                        applyRouteFeatures(resp.body()!!.features, isRerouting)
                    } else {
                        Toast.makeText(context, "경로 탐색에 실패했습니다.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "네트워크 연결이 불안정합니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // 재탐색 진입점 (NavigationManager에서 호출)
    fun findFloodAvoidRoute(
        start: TMapPoint,
        end: TMapPoint,
        isRerouting: Boolean = false
    ) {
        // 우회 없이 일반 경로로 탐색
        findRoute(start, end, isRerouting)
    }

    // ──────────────────────────────────────────
    // 경로 포인트 → 침수 배너 상태 계산
    // ──────────────────────────────────────────
    /**
     * 경로 포인트 중 floodDataset 셀과 ROUTE_FLOOD_CHECK_RADIUS_M 이내인 것이 있으면
     * 최고 위험도를 기준으로 배너 상태를 반환합니다.
     *
     * DANGER  : 위험도 70 이상 셀이 경로에 걸침
     * CAUTION : 위험도 50~69 셀이 경로에 걸침
     * NONE    : 해당 없음
     */
    private fun calcFloodBannerState(routePoints: List<TMapPoint>): FloodBannerState {
        if (floodDataset.cells.isEmpty() || routePoints.isEmpty()) return FloodBannerState.NONE

        var maxRisk = 0
        for (pt in routePoints) {
            for (cell in floodDataset.cells) {
                if (haversineM(pt.latitude, pt.longitude, cell.centerLat, cell.centerLon)
                    < ROUTE_FLOOD_CHECK_RADIUS_M) {
                    if (cell.riskLevel > maxRisk) maxRisk = cell.riskLevel.toInt()
                    if (maxRisk >= RISK_DANGER) return FloodBannerState.DANGER // 조기 종료
                }
            }
        }
        return when {
            maxRisk >= RISK_DANGER  -> FloodBannerState.DANGER
            maxRisk >= RISK_CAUTION -> FloodBannerState.CAUTION
            else                    -> FloodBannerState.NONE
        }
    }

    // ──────────────────────────────────────────
    // 경로 적용 (공통)
    // ──────────────────────────────────────────
    private fun applyRouteFeatures(
        features: List<RouteFeature>,
        isRerouting: Boolean
    ) {
        val points = extractPoints(features)
        val steps  = extractSteps(features, stepIndexOffset = 0)

        allRoutePoints.clear()
        allRoutePoints.addAll(points)
        routeSteps.clear()
        routeSteps.addAll(steps)

        val bannerState = calcFloodBannerState(points)
        onFloodBanner?.invoke(bannerState)
        drawPolyline()

        val totalTime     = extractTotalTime(features)
        val totalDistance = extractTotalDistance(features)

        if (isRerouting) {
            upcomingSteps.clear()
            upcomingSteps.addAll(routeSteps)
            onRerouteComplete()
        } else {
            onRouteReady("자동차 ${totalTime / 60}분 (%.1fkm)".format(totalDistance / 1000.0))
        }
    }

    // ──────────────────────────────────────────
    // RouteFeature → 폴리라인 포인트 추출
    // ──────────────────────────────────────────
    private fun extractPoints(features: List<RouteFeature>): List<TMapPoint> {
        val pts = mutableListOf<TMapPoint>()
        features.forEach { f ->
            if (f.geometry.type == "LineString") {
                val arr = f.geometry.coordinates.asJsonArray
                for (i in 0 until arr.size()) {
                    val c = arr[i].asJsonArray
                    pts.add(TMapPoint(c[1].asDouble, c[0].asDouble))
                }
            }
        }
        return pts
    }

    // ──────────────────────────────────────────
    // RouteFeature → 방향 안내 스텝 추출
    // ──────────────────────────────────────────
    private fun extractSteps(
        features: List<RouteFeature>,
        stepIndexOffset: Int
    ): List<RouteStep> {
        val steps = mutableListOf<RouteStep>()
        features.forEach { f ->
            if (f.geometry.type == "Point") {
                val c    = f.geometry.coordinates.asJsonArray
                val props = f.properties
                val desc = props.description
                val turn = props.turnType
                val idx  = props.pointIndex
                if (desc != null && turn != null && idx != null) {
                    val isDir = desc.contains("좌") || desc.contains("우") ||
                            desc.contains("회전") || desc.contains("출발") ||
                            desc.contains("도착") || desc.contains("직진") ||
                            desc.contains("고속") || desc.contains("방면")
                    if (isDir && desc.length > 2) {
                        steps.add(
                            RouteStep(
                                pointIndex  = idx + stepIndexOffset,
                                coordinate  = TMapPoint(c[1].asDouble, c[0].asDouble),
                                description = desc,
                                turnType    = turn,
                                distance    = props.totalDistance ?: 0
                            )
                        )
                    }
                }
            }
        }
        return steps
    }

    private fun extractTotalTime(features: List<RouteFeature>): Int =
        features.firstNotNullOfOrNull { it.properties.totalTime } ?: 0

    private fun extractTotalDistance(features: List<RouteFeature>): Int =
        features.firstNotNullOfOrNull { it.properties.totalDistance } ?: 0

    // ──────────────────────────────────────────
    // TMap 경로 API 요청 body 생성
    // ──────────────────────────────────────────
    private fun buildRouteBody(
        start: TMapPoint,
        end: TMapPoint
    ): com.google.gson.JsonObject = com.google.gson.JsonObject().apply {
        addProperty("startX",       start.longitude.toString())
        addProperty("startY",       start.latitude.toString())
        addProperty("endX",         end.longitude.toString())
        addProperty("endY",         end.latitude.toString())
        addProperty("reqCoordType", "WGS84GEO")
        addProperty("resCoordType", "WGS84GEO")
        addProperty("startName",    "출발지")
        addProperty("endName",      "목적지")
        addProperty("trafficInfo",  "Y")
    }

    // ──────────────────────────────────────────
    // 폴리라인 그리기
    // ──────────────────────────────────────────
    fun drawPolyline() {
        tMapView.removeTMapPolyLine("route")
        if (allRoutePoints.isEmpty()) return

        val poly = TMapPolyLine("route", ArrayList(allRoutePoints)).apply {
            setLineColor(AndroidColor.parseColor("#215CF3"))
            setLineWidth(8f)
            setOutLineColor(AndroidColor.parseColor("#1976D2"))
            setOutLineWidth(2f)
        }
        tMapView.addTMapPolyLine(poly)
        tMapView.postInvalidate()
    }

    // ──────────────────────────────────────────
    // 경로 초기화
    // ──────────────────────────────────────────
    fun clearRoute(currentLocation: TMapPoint?) {
        tMapView.removeAllTMapPolyLine()
        tMapView.removeTMapMarkerItem("destination")
        destinationPoint = null
        destinationName = ""
        onFloodBanner?.invoke(FloodBannerState.NONE)
        currentLocation?.let {
            tMapView.setCenterPoint(it.latitude, it.longitude)
            tMapView.zoomLevel = 15
        }
    }

    fun prepareNavigation() {
        upcomingSteps.clear()
        upcomingSteps.addAll(routeSteps)
    }

    // ──────────────────────────────────────────
    // 텍스트 검색 후 바로 경로 탐색
    // ──────────────────────────────────────────
    fun searchAndRoute(destQuery: String, startPoint: TMapPoint) {
        scope.launch(Dispatchers.IO) {
            try {
                val resp = RetrofitClient.tmapService.searchPOI(
                    appKey  = BuildConfig.TMAP_APP_KEY,
                    keyword = destQuery
                )
                withContext(Dispatchers.Main) {
                    val list = resp.body()?.searchPoiInfo?.pois?.poiList
                    if (resp.isSuccessful && !list.isNullOrEmpty()) {
                        setDestination(list.first(), startPoint)
                    } else {
                        Toast.makeText(context, "도착지를 찾을 수 없습니다.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "네트워크 오류가 발생했습니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ──────────────────────────────────────────
    // 유틸
    // ──────────────────────────────────────────
    private fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val R    = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a    = sin(dLat / 2).pow(2) +
                   cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return R * 2 * atan2(sqrt(a), sqrt(1 - a))
    }
}
