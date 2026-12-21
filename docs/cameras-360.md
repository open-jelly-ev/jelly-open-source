# Câmeras 360 da IHU629G — como acessar o feed

Como o pipeline de câmeras surround funciona na IHU629G (testado no Geely
EX2 / Flyme Auto, Android 9 test-keys). Referência de implementação: o app
`br.com.central.dualdashcam` v0.8.4 (vc61), a dashcam que a comunidade usa.

## Big picture

On IHU629G **Camera2 enumerates 0 devices** (`dumpsys media.camera`), so a
Camera2-based dashcam (e.g. EVCam on Galaxy E5) cannot work. Instead the app
talks raw `Parcel`/`IBinder` transactions to the system service
**`bdstar.render.engine`** — the vendor EVS (Extended View System) render
engine — and receives the stitched camera feed into a SurfaceTexture.

## What is `bdstar.render.engine` (verified on device)

Native Binder service published by **`/system/lib64/libevs_service.so`**
inside the **`/system/bin/evsengine` process (runs as root)** — service #134
in `service list`. It is the vendor (BDStar) EVS render engine that owns
the surround cameras:

- Server class `android::EvsEngineServer`; exported methods:
  `setAvmAction(int,int)` and `setPreviewParam(sp<Surface>, const char*,
  const char*)` — matching the app's TX_OPEN_CAMERA=1 /
  TX_SET_PREVIEW_PARAM=2 transactions.
- Opens the AVM camera itself (`AVM > openCamera OK`, `startStream OK`,
  `getNewFrame`) and reads sysfs nodes
  `/sys/devices/platform/odm/odm:internel_avm/{avm_link_status,err_status}`.
- Renders into client-supplied Surfaces via IGraphicBufferProducer
  (BufferQueue); uses `libevs_render.so` internally; per-function
  format/width/height come from
  `/system/etc/automotive/evs_engine/engine_config.json`
  (cameraId `avm`, 5120x800 yuyv).
- `mDvrCameraLock`/`mAvmSignal`/`mDvrCameraSignal` serialize access because
  AVM (360 view) and DVR share the same physical cameras.
- Official Java client path: `libevs_client_jni.so` (`EvsEngineClient`,
  `nativeSetPreviewSurface`), wrapped by `librender_engine.so` bundled in
  `/system/app/GeelyAutoGallery` — the stock gallery/AVM app.
- DualDashcam bypasses the JNI client entirely and talks raw `Parcel`
  transactions to the service.

## EVS path (this is what a dashcam needs)

`camera/EvsBinderClient.java`:
- `ServiceManager.getService("bdstar.render.engine")` -> IBinder
- transaction codes: `TX_OPEN_CAMERA=1`, `TX_SET_PREVIEW_PARAM=2`
- extracts the IGBP (IGraphicBufferProducer) binder of a Surface either via
  `Surface.getBinder()` reflection or by scanning the parceled Surface at
  offset 12 -> `attachDvrSurface()`
- previewType values: `"avm"`, `"rvc"`, `"dvr"`; camera id `"avm"`.
- Recording attaches with `previewType="dvr"`.

`camera/EvsGlPipeline.java`:
- Input: `SurfaceTexture` bound to an external OES texture,
  `FEED_WIDTH=1920, FEED_HEIGHT=800`.
- The feed packs **4 cameras in a 2x2 grid** (shader selects via
  `uQuadSelect`, `coord*0.5 + quad*0.5`).
- Quadrant map (from RearCamPipService): 0=left, 1=right, 2=front(?), 3=rear.
- Dewarp fragment shader: per-quadrant intrinsics `uIntr0..3`, distortion
  `uDist0..3`, projection mode `uProj` (RECTILINEAR / CYLINDRICAL / SPHERICAL /
  STEREOGRAPHIC), `uView` rotation, `uMaxTheta=1.66rad`, flip/rotate uniforms.
- Output consumers: `CONSUMER_MAIN` preview, `CONSUMER_PIP` PiP, and the
  MediaCodec encoder input surface (`EGL_RECORDABLE_ANDROID=12610` config).
- Input watchdog 6s; on reattach it rebuilds the BufferQueue
  (new SurfaceTexture/Surface).

`EvsPipelineService`: foreground service hosting the pipeline.

## Vehicle state (android.car via reflection)

`Car.getCarManager("property")` -> `CarPropertyManager.getIntProperty` /
`registerCallback` (all reflective):

| ID (dec) | name (dumpsys) | use |
|---|---|---|
| 289408001 (0x11400401) | CURRENT_GEAR | GearMonitor: 2=Reverse hides PiP |
| 557883909 (0x2140a205) | BCM_TURN_LEVER_STATUS | TurnSignalMonitor: 0=none,1=left,2=right -> blind-spot PiP |

Stock DVR controller (`dvr/CarDvrController`): VHAL ids `557862917`
(DVR_MODE) .. `557862976` (AVM_DISPLAY_SWITCH): record/snapshot/emergency/
SD status/AVM_CAMERA_POWER_ON(557862996) etc. Full map in
`vhal.md` — o dump completo sai de `dumpsys car_service` na sua unidade.

## External control (RearCamPipService)

- Exported service protected by signature permission
  `br.com.central.dualdashcam.permission.CONTROL_REAR_PIP`.
- `onBind` returns null — controlled via startService intents:
  `br.com.central.dualdashcam.action.SHOW_REAR_PIP` / `.HIDE_REAR_PIP`.
- com.ex.auto declares that uses-permission => Sapo app drives the PiP.
- PiP rendered as WindowManager overlay (type 2038).

## Signing

AOSP testkey (c8a2e9bc...) => platform-signed under the test-keys build.

## Recipe for our own dashcam

1. Forget Camera2. Either replicate `EvsBinderClient` Parcel transactions to
   `bdstar.render.engine`, or attach to the EVS feed the same way.
2. Minimal path: `connect()` -> `attachDvrSurface(surface)` with a
   SurfaceTexture sized 1920x800; split the 2x2 mosaic; optional GL dewarp
   (copy shader/params if you want flat views instead of raw quadrants).
3. To also control the stock DVR (DVR_* props) use CarPropertyManager the
   same way (same signature level required).
4. Needs `android.uid.system`-level privileges: sign with the AOSP testkey
   + sharedUserId (see signing notes).
