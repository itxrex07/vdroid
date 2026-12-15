# vdroid-container

An embeddable Android application virtualization SDK that runs isolated **Guest Apps** inside a **Host** application across multiple **Profiles**.

## Language

**Host**:
The embedding Android application that integrates the **Container** SDK and declares its required manifest components.
_Avoid_: Parent app, outer app

**Container**:
The isolated virtualization runtime, process sandbox, and public SDK surface embedded within a **Host**.
_Avoid_: Virtual space, sandbox, engine (in public API)

**Guest App**:
An Android application installed and executed inside a **Container** **Profile** rather than directly by the Android OS.
_Avoid_: Clone, virtual app, target app

**Profile**:
An isolated user-space partition within a **Container** (backed by an integer `profileId`, formerly `userId`) that separates **Guest App** data and state.
_Avoid_: User, space, slot
