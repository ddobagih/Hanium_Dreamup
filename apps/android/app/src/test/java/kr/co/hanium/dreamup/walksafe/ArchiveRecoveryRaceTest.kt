package kr.co.hanium.dreamup.walksafe
import java.io.IOException
import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.navigation.session.*
import kr.co.hanium.dreamup.walksafe.network.GatewayCapacityProcessState
import kr.co.hanium.dreamup.walksafe.session.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
/** Actual Acq worker/archive/ACK lanes. SDK facts and environment decision are controlled inputs. */
class ArchiveRecoveryRaceTest {
 @After fun clear()=GatewayCapacityProcessState.resetForTests()
 @Test fun recoveredGpsBeforeArchiveUiCompletionRetainsAndRetriesOneOriginalIntent() {
  val f=fixture(); val c:RouteAcquisitionController=read(f,"controller");val run:NavigationRunState=read(f,"run")
  val destination:RoutePoint=read(f,"destination");val fix:TrustedLocation=read(f,"fix")
  call<Unit>(f,"prepareArchive");c.requestRoute(destination,"user_destination",true);call<Unit>(f,"runWorker");call<Unit>(f,"runUi")
  assertFalse(run.navigator.hasRoute());assertTrue(read<List<Runnable>>(f,"io").isNotEmpty())
  put(f,"now",2500L);put(f,"outputsAllowed",false)
  call<Unit>(f,"runIo") // current ACK admission observes the real closed environment gate
  assertFalse(run.navigator.hasRoute())
  put(f,"now",2700L);put(f,"location",fix.copy(elapsedRealtimeMs=2600L));put(f,"outputsAllowed",true)
  call<Unit>(f,"runUi") // terminal for old response must use recovered newer raw fix once
  assertEquals(2,read<Int>(f,"transportCalls"));assertFalse(run.navigator.hasRoute())
  call<Unit>(f,"runWorker");call<Unit>(f,"runUi");assertFalse(run.navigator.hasRoute())
  call<Unit>(f,"runIo");call<Unit>(f,"runUi")
  assertTrue(run.navigator.hasRoute());assertNull(c.explicitStart);assertFalse(c.requestPending)
  c.continuePendingExplicitRouteStartIfReady();call<Unit>(f,"runUi")
  assertEquals(2,read<Int>(f,"transportCalls"));assertTrue(read<List<String>>(f,"spoken").isEmpty())
  println("ACK_RECOVERY requests=${read<Int>(f,"transportCalls")} route=${run.navigator.currentRouteId()} pending=${c.explicitStart} statuses=${read<List<String>>(f,"statuses")}")
 }
 @Test fun firstInstallAndUnacknowledgedReplacementDoNotCancelNavigation() {
  val f=fixture();val c:RouteAcquisitionController=read(f,"controller");val run:NavigationRunState=read(f,"run")
  val actual:RouteAcquisitionController.Effects=read(c,"effects");var cancels=0
  put(c,"effects",object:RouteAcquisitionController.Effects by actual {
   override fun cancelNavigationSpeech() {cancels++;actual.cancelNavigationSpeech()}
  })
  call<Unit>(f,"prepareArchive");c.requestRoute(read(f,"destination"),"user_destination",true)
  call<Unit>(f,"runWorker");call<Unit>(f,"runUi");assertEquals(0,cancels);assertFalse(run.navigator.hasRoute())
  call<Unit>(f,"runIo");call<Unit>(f,"runUi");assertTrue(run.navigator.hasRoute());assertEquals(0,cancels)
  val oldId=run.navigator.currentRouteId();put(f,"routeOffsetM",30.0)
  c.requestRoute(read(f,"destination"),"user_destination",true);call<Unit>(f,"runWorker");call<Unit>(f,"runUi")
  assertEquals(oldId,run.navigator.currentRouteId());assertEquals(0,cancels)
  assertTrue(c.requestPending);assertTrue(read<List<Runnable>>(f,"io").isNotEmpty())
  c.cancelActiveRouteRequest(true);call<Unit>(f,"runIo");call<Unit>(f,"runUi")
  assertEquals(oldId,run.navigator.currentRouteId());assertEquals(0,cancels)
 }
 @Test fun newSessionBeforeArchiveAckNeverInstallsOrRetriesOldResponse() {
  val f=fixture();val c:RouteAcquisitionController=read(f,"controller");val run:NavigationRunState=read(f,"run")
  call<Unit>(f,"prepareArchive");c.requestRoute(read(f,"destination"),"user_destination",true);call<Unit>(f,"runWorker");call<Unit>(f,"runUi")
  put(f,"generation",read<Long>(f,"generation")+1L)
  call<Unit>(f,"runIo");call<Unit>(f,"runUi")
  assertFalse(run.navigator.hasRoute());assertNull(c.explicitStart);assertEquals(1,read<Int>(f,"transportCalls"))
 }

 @Test fun approvedResumeDeniedAtArchiveAckRetriesOnceFromNewFix() {
  for (recoveredBeforeAck in listOf(false, true)) {
   val f = beginApprovedResume()
   val c = f.controller
   f.runWorker(); f.runUi()
   assertTrue(f.io.isNotEmpty())

   f.outputsAllowed = false
   f.runIo()
   assertNull(f.stored)
   assertFalse(f.run.navigator.hasRoute())
   assertNull(f.startSpeech.pending)
   if (recoveredBeforeAck) f.recoverWithNewFix()
   f.runUi()
   assertNull("A resume must not become an ordinary destination start", c.explicitStart)
   assertFalse(f.run.navigator.hasRoute())
   assertNull(f.startSpeech.pending)
   if (!recoveredBeforeAck) {
    f.outputsAllowed = true
    repeat(2) { c.continuePendingExplicitRouteStartIfReady() }
    assertFalse(c.requestPending)
    assertFalse(f.run.active)
    assertEquals(1, f.transportCalls)
    f.recoverWithNewFix()
   }

   repeat(3) { c.continuePendingExplicitRouteStartIfReady() }
   assertEquals(2, f.transportCalls)
   assertEquals("walk_resume", c.requestReason)
   assertEquals(listOf(f.destination, f.destination), f.requestedDestinations)
   assertTrue(f.requestedSessions.all { it === f.session })
   assertFalse(f.run.navigator.hasRoute())
   f.runWorker(); f.runUi(); f.runIo(); f.runUi()
   assertTrue(f.run.navigator.hasRoute())
   assertTrue(requireNotNull(f.startSpeech.pending).isCurrent())
   c.continuePendingExplicitRouteStartIfReady()
   assertEquals(2, f.transportCalls)
  }
 }

 @Test fun retiredResumeOwnerCannotInstallOrRetryAfterArchiveGateRefusal() {
  for (retireBeforeAck in listOf(false, true)) {
   val f = beginApprovedResume()
   val c = f.controller
   f.runWorker(); f.runUi()
   f.outputsAllowed = false
   f.runIo()
   if (!retireBeforeAck) f.runUi()
   f.generation++
   if (retireBeforeAck) assertTrue(c.retireRouteRequestForGatewayTransition(f.gateway()))
   f.recoverWithNewFix()
   f.runUi()
   repeat(3) { c.continuePendingExplicitRouteStartIfReady() }
   assertFalse(f.run.navigator.hasRoute())
   assertFalse(c.requestPending)
   assertNull(c.explicitStart)
   assertNull(f.startSpeech.pending)
   assertEquals(1, f.transportCalls)
  }
 }

 @Test fun expiredResumeAuthorizationRetiresTheGpsWait() {
  val f = beginApprovedResume()
  val c = f.controller
  f.runWorker(); f.runUi()
  f.outputsAllowed = false
  f.runIo(); f.runUi()
  f.permission.authenticationExpired()
  f.recoverWithNewFix()
  c.continuePendingExplicitRouteStartIfReady()
  f.permission.authenticated(f.session.actorId)
  c.continuePendingExplicitRouteStartIfReady()
  assertEquals(1, f.transportCalls)
  assertFalse(c.requestPending)
  assertFalse(f.run.navigator.hasRoute())
 }

 @Test fun hardArchiveFailureDoesNotRetryWhenGpsAlsoCloses() {
  val f = beginApprovedResume()
  val c = f.controller
  f.runWorker(); f.runUi()
  var writeAttempted = false
  f.allowStoreWrite = {
   writeAttempted = true
   f.outputsAllowed = false
   false
  }
  f.runIo(); f.runUi()
  assertTrue(writeAttempted)
  assertNull(f.stored)
  f.recoverWithNewFix()
  c.continuePendingExplicitRouteStartIfReady()
  assertEquals(1, f.transportCalls)
  assertFalse(c.requestPending)
  assertFalse(f.run.navigator.hasRoute())
 }

 @Test fun completedResumeHttpMayWaitForGpsButProviderRejectionDoesNotRetry() {
  for (providerRejected in listOf(false, true)) {
   val f = beginApprovedResume()
   val c = f.controller
   f.beforeResponse = {
    f.outputsAllowed = false
    if (providerRejected) throw IOException("walking route rejected")
   }
   f.runWorker(); f.runUi()
   assertFalse(c.requestPending)
   assertFalse(f.run.navigator.hasRoute())
   assertNull(f.startSpeech.pending)
   assertNull(c.explicitStart)
   f.recoverWithNewFix()
   repeat(3) { c.continuePendingExplicitRouteStartIfReady() }
   assertEquals(if (providerRejected) 1 else 2, f.transportCalls)
  }
 }

 private fun beginApprovedResume() = RouteInitialConnectionRecoveryTest.Fixture().apply {
  prepareArchive()
  run.selectDestination(destination)
  run.markRequestActive()
  controller.installRequestedRoute(WalkingRoute("STAIR_AVOID", WalkingRouteSummary(100, 90),
   listOf(RoutePoint(fix.latitude, fix.longitude), destination), emptyList()),
   destination, fix, null, "user_destination")
  lifecycle.handle(WalkSessionEvent.RecheckRequested)
  assertEquals(WalkSessionState.PAUSED, lifecycle.snapshot().state)
  controller.suspendNavigationForRecovery(controller.cancelNavigationRequestsForPause())
  val readiness = WalkSessionReadinessCollector(lifecycle.snapshot().epoch,
   WalkSessionReadinessPlan(WalkSessionAction.RESUME_WALK, WalkSessionMode.FULL))
  readiness.plan.requiredRequirements.forEach {
   readiness.record(WalkSessionReadinessObservation(lifecycle.snapshot().epoch, it, WalkSessionReadinessStatus.READY))
  }
  lifecycle.handle(WalkSessionEvent.RecoveryRecheckCompleted(readiness.build(now)))
  val token = requireNotNull(lifecycle.snapshot().confirmationToken)
  lifecycle.handle(WalkSessionEvent.ResumeConfirmationReceived(WalkSessionResumeConfirmation.START, token))
  controller.completeAdmittedResume(token.epoch, publishCompletion = {})
  assertEquals("walk_resume", controller.requestReason)
  assertEquals(1, transportCalls)
 }

 private fun RouteInitialConnectionRecoveryTest.Fixture.recoverWithNewFix() {
  now = 2_700L
  location = fix.copy(elapsedRealtimeMs = 2_600L)
  outputsAllowed = true
 }

 companion object {
  fun fixture():Any=Class.forName("kr.co.hanium.dreamup.walksafe.navigation.session.RouteInitialConnectionRecoveryTest\$Fixture").getDeclaredConstructor().apply{isAccessible=true}.newInstance()
  @Suppress("UNCHECKED_CAST") fun <T> read(o:Any,n:String)=o.javaClass.getDeclaredField(n).apply{isAccessible=true}.get(o) as T
  fun put(o:Any,n:String,v:Any?) {o.javaClass.getDeclaredField(n).apply{isAccessible=true}.set(o,v)}
  @Suppress("UNCHECKED_CAST") fun <T> call(o:Any,n:String,vararg a:Any?):T=o.javaClass.declaredMethods.single{it.name==n&&it.parameterCount==a.size}.apply{isAccessible=true}.invoke(o,*a) as T
 }
}
