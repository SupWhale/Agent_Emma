Fallout 4 모드 "ThirstSwap"의 Papyrus 코드를 작성하는 작업입니다. 원격 서버 명령(ssh_exec)은 쓰지 마세요. 필요한 정보는 아래에 모두 있습니다. 코드는 작업 공간에 써도 되지만, 최종 결과(result)에 모든 파일의 전체 내용을 코드 블록으로 그대로 붙여 주세요. 결과를 받아서 다른 PC로 옮겨야 합니다.

## 기능
갈증 타파(Thirst Zapper)에 맞은 남성 인간 NPC를 그 자리에서 나나코 종족 여성 NPC로 교체합니다. 원래 NPC가 입던 옷과 장비는 그대로 옮겨 입힙니다.

## 확인된 데이터
- 무기: DLCNukaWorld.esm의 DLC04_ThirstZapper (로컬 FormID 0x007BC8)
- 종족 플러그인: AnimeRace_Nanako.esp (마스터: Fallout4.esm, DLCCoast.esm)
  - 종족: nanaRace (로컬 0x000F99), nana2Race (로컬 0x0020ED)
  - 두 종족 모두 ArmorRace가 HumanRace(Fallout4.esm 0x013746)라서 바닐라 옷이 그대로 맞습니다.
  - 프리셋 NPC 18개(이걸 생성 템플릿으로 씀): Nana1_Preset1~3 (0x001F4E, 0x001F5B, 0x001F4C), Nana2_Preset1~3 (0x001F6F, 0x001F70, 0x001F71), Nana3_Preset1~3 (0x001F94, 0x001F95, 0x001F96), Nana1a_Preset1~3 (0x00200E~0x002010), Nana2a_Preset1~3 (0x002011~0x002013), Nana3a_Preset1~3 (0x002014~0x002016)
- 나나코 전용 스켈레톤: meshes\Actors\Character\CharacterAssets\Nanako\skeleton.nif (1인칭: _1stPerson\CharacterAssets\Nanako\skeleton.nif). 종족 기록은 현재 바닐라 skeleton.nif 경로를 가리킵니다.

## 설계 (꼭 지킬 것)
1. **피격 감지:** 무기 기록은 수정하지 않습니다. 시작 퀘스트 TS_StartQuest가 플레이어에게 퍼크 TS_Perk를 줍니다. 퍼크의 Entry Point는 "Apply Combat Hit Spell"이고, 조건은 무기가 DLC04_ThirstZapper일 때, 주문은 TS_SwapSpell입니다.
2. **대상 조건** (마법 효과 조건과 스크립트 양쪽에서 모두 검사):
   - 남성, 종족은 HumanRace만
   - 다음은 제외: 플레이어, 사망, IsEssential, 보호(protected), 동료(CurrentCompanionFaction), 아이, 파워아머 착용(IsInPowerArmor), 퀘스트 별칭 NPC(FormList TS_ExcludeList와 키워드 TS_NoSwap)
   - 같은 대상이 중복 처리되지 않도록 잠금을 둡니다(진행 중임을 표시하는 키워드나 세력).
3. **교체 스크립트** (TS_SwapEffectScript extends ActiveMagicEffect, OnEffectStart):
   1. 위치, 회전, 표시 이름, 플레이어 적대 여부를 기록합니다. 세력은 FormList TS_FactionList를 돌며 IsInFaction으로 확인하고 랭크까지 저장합니다.
   2. 연출: EffectShader 속성을 0.5초 재생합니다.
   3. LeveledActor TS_NanaLvl(프리셋 18개)에서 PlaceActorAtMe로 생성합니다.
   4. 원래 NPC의 소지품을 RemoveAllItems로 새 NPC에게 옮기고, **입고 있던 옷·장비·무기를 새 NPC에게 다시 장착시킵니다.** 장착 목록은 옮기기 전에 확보하세요. 바닐라 Papyrus만으로 장착품을 나열하기 어려우면 F4SE의 Actor.GetWornItem(슬롯)을 써서 0~43 슬롯을 순회해도 됩니다. 이 경우 F4SE 의존이라고 명시하세요.
   5. SetDisplayName으로 원래 이름을 옮기고, 세력과 랭크를 복원합니다. 적대적이었으면 StartCombat(Player)를 호출합니다.
   6. 원래 NPC는 Disable 후 Delete합니다. 새 NPC는 일반 NPC처럼 셀 리셋 때 정리되게 둡니다.
4. **스켈레톤:** 나나코 스켈레톤은 생성되는 NPC에만 적용합니다. 플레이어 종족은 건드리지 않아야 하므로 nanaRace를 직접 덮어쓰지 않습니다. 대신 nanaRace를 복제한 TS_NanaNPCRace를 만들어 스켈레톤 경로만 Nanako\skeleton.nif로 바꾸고, 생성 템플릿 NPC들이 이 종족을 쓰게 합니다. 복제 종족을 쓸 때 생기는 문제(헤드파트 종족 목록 FormList 등록, 얼굴 데이터 경로 등)와 해결책을 문서에 적으세요.

## 결과물
1. Papyrus 소스(.psc) 전체: TS_StartQuestScript, TS_SwapEffectScript, 필요하면 기타 파일. 모든 외부 참조는 Property로 받고, 하드코딩된 FormID는 쓰지 마세요.
2. ThirstSwap.esp 레코드 명세: ESL 플래그가 붙은 ESP, 마스터 목록, 레코드별 EditorID·종류·핵심 필드·조건(Condition 함수와 값)
3. 가능하면 위 레코드를 만들어 주는 xEdit(FO4Edit) Pascal 스크립트
4. 테스트 체크리스트, 그리고 알려진 한계(얼굴 데이터 미리 생성 필요 여부 등)

끝나는 조건: 위 4가지를 result에 모두 담았을 때입니다.
